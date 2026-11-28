package net.luis.artifactory.handler.format;

import net.luis.artifactory.handler.format.GoModule.InvalidModuleException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the module paths, versions, module zips and endpoints of the Go module proxy.<br>
 */
class GoModuleTest {
	
	@TempDir
	Path directory;
	
	private Path zip(Map<String, String> files) throws IOException {
		Path file = Files.createTempFile(this.directory, "module", ".zip");
		try (OutputStream output = Files.newOutputStream(file); ZipOutputStream zip = new ZipOutputStream(output)) {
			for (Map.Entry<String, String> entry : files.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue().getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		}
		return file;
	}
	
	private void assertInvalidZip(String message, Map<String, String> files) throws IOException {
		Path file = this.zip(files);
		InvalidModuleException e = assertThrows(InvalidModuleException.class, () -> GoModule.readZip(file, "example.com/mod", "v1.0.0"));
		assertTrue(e.getMessage().contains(message), e.getMessage());
	}
	
	@Test
	void escapesUpperCaseLetters() {
		assertEquals("github.com/!azure/azure-sdk-for-go", GoModule.escape("github.com/Azure/azure-sdk-for-go"));
		assertEquals("v1.0.0-!r!c1", GoModule.escape("v1.0.0-RC1"));
		assertEquals("github.com/Azure/azure-sdk-for-go", GoModule.unescape("github.com/!azure/azure-sdk-for-go"));
		assertEquals("v1.0.0-RC1", GoModule.unescape("v1.0.0-!r!c1"));
		assertNull(GoModule.unescape("github.com/Azure/x"), "an upper case letter is not escaped");
		assertNull(GoModule.unescape("github.com/!/x"));
		assertNull(GoModule.unescape("github.com/x!"));
	}
	
	@Test
	void canonicalAndPseudoVersions() {
		assertTrue(GoModule.isCanonicalVersion("v1.2.3"));
		assertTrue(GoModule.isCanonicalVersion("v1.2.3-rc.1"));
		assertTrue(GoModule.isCanonicalVersion("v2.0.0+incompatible"));
		assertTrue(GoModule.isCanonicalVersion("v0.0.0-20260101120000-abcdef123456"));
		assertFalse(GoModule.isCanonicalVersion("1.2.3"), "the v is required");
		assertFalse(GoModule.isCanonicalVersion("v1.2"), "a canonical version has three parts");
		assertFalse(GoModule.isCanonicalVersion("v1.02.3"));
		assertFalse(GoModule.isCanonicalVersion("v1.2.3-rc.01"));
		assertFalse(GoModule.isCanonicalVersion("v1.2.3+build"), "only +incompatible is allowed as build metadata");
		assertTrue(GoModule.isPseudoVersion("v0.0.0-20260101120000-abcdef123456"));
		assertTrue(GoModule.isPseudoVersion("v1.2.4-0.20260101120000-abcdef123456"));
		assertTrue(GoModule.isPseudoVersion("v1.2.3-pre.0.20260101120000-abcdef123456"));
		assertTrue(GoModule.isPseudoVersion("v2.0.1-0.20260101120000-abcdef123456+incompatible"));
		assertFalse(GoModule.isPseudoVersion("v1.2.3-rc.1"));
		assertFalse(GoModule.isPseudoVersion("v1.2.3"));
	}
	
	@Test
	void latestFollowsTheRulesOfTheGoCommand() {
		assertEquals("v1.10.0", GoModule.latest(List.of("v1.2.0", "v1.10.0", "v1.11.0-rc.1", "v1.12.1-0.20260101120000-abcdef123456")));
		assertEquals("v1.11.0-rc.1", GoModule.latest(List.of("v1.11.0-rc.1", "v1.12.1-0.20260101120000-abcdef123456")), "a pre-release without release");
		assertEquals("v0.0.0-20260102120000-abcdef123456", GoModule.latest(List.of("v0.0.0-20260101120000-abcdef123456", "v0.0.0-20260102120000-abcdef123456")), "only pseudo-versions");
		assertEquals("v1.5.0", GoModule.latest(List.of("v1.5.0", "v2.0.0+incompatible")), "incompatible versions only without a compatible release");
		assertEquals("v3.0.0+incompatible", GoModule.latest(List.of("v2.0.0+incompatible", "v3.0.0+incompatible")));
		assertNull(GoModule.latest(List.of("master", "1.0.0")));
	}
	
	@Test
	void checksModulePaths() throws InvalidModuleException {
		GoModule.checkModulePath("example.com/team/lib");
		GoModule.checkModulePath("github.com/Azure/azure-sdk-for-go/v2");
		GoModule.checkModulePath("gopkg.in/yaml.v3");
		for (String invalid : List.of("", "example/lib", "Example.com/lib", "-example.com/lib", "example.com//lib", "example.com/lib/", "example.com/.lib",
			"example.com/lib.", "example.com/lib/v1", "example.com/lib/v02", "example.com/a b", "example.com/a@b", "example.com/con", "example.com/lib~1", "gopkg.in/yaml",
			"example.com/" + "x".repeat(GoModule.MAX_PATH_LENGTH))) {
			assertThrows(InvalidModuleException.class, () -> GoModule.checkModulePath(invalid), invalid);
		}
	}
	
	@Test
	void checksTheMajorVersionOfThePath() throws InvalidModuleException {
		GoModule.checkPathMajor("example.com/lib", "v1.2.3", true);
		GoModule.checkPathMajor("example.com/lib", "v0.1.0", true);
		GoModule.checkPathMajor("example.com/lib/v2", "v2.0.0", true);
		GoModule.checkPathMajor("example.com/lib", "v2.0.0+incompatible", false);
		GoModule.checkPathMajor("gopkg.in/yaml.v3", "v3.0.1", true);
		assertThrows(InvalidModuleException.class, () -> GoModule.checkPathMajor("example.com/lib", "v2.0.0", true));
		assertThrows(InvalidModuleException.class, () -> GoModule.checkPathMajor("example.com/lib/v2", "v3.0.0", true));
		assertThrows(InvalidModuleException.class, () -> GoModule.checkPathMajor("example.com/lib", "v2.0.0+incompatible", true), "the module has a go.mod");
		assertThrows(InvalidModuleException.class, () -> GoModule.checkPathMajor("example.com/lib/v2", "v2.0.0+incompatible", false));
		assertThrows(InvalidModuleException.class, () -> GoModule.checkPathMajor("example.com/lib", "v1.0.0+incompatible", false));
		assertThrows(InvalidModuleException.class, () -> GoModule.checkPathMajor("gopkg.in/yaml.v3", "v2.0.0", true));
	}
	
	@Test
	void readsTheModuleDirective() {
		assertEquals("example.com/mod", GoModule.moduleDirective("// comment\nmodule example.com/mod // trailing\n\ngo 1.22\n"));
		assertEquals("example.com/mod", GoModule.moduleDirective("module \"example.com/mod\"\n"));
		assertEquals("example.com/mod", GoModule.moduleDirective("module (\n\texample.com/mod\n)\n"));
		assertNull(GoModule.moduleDirective("modules example.com/mod\ngo 1.22\n"));
		assertNull(GoModule.moduleDirective("go 1.22\n"));
	}
	
	@Test
	void readsAValidModuleZip() throws Exception {
		Map<String, String> files = new LinkedHashMap<>();
		files.put("example.com/mod@v1.0.0/go.mod", "module example.com/mod\n");
		files.put("example.com/mod@v1.0.0/mod.go", "package mod\n");
		files.put("example.com/mod@v1.0.0/internal/.hidden", "x");
		files.put("example.com/mod@v1.0.0/sub/", "");
		GoModule.ModuleZip zip = GoModule.readZip(this.zip(files), "example.com/mod", "v1.0.0");
		assertEquals("module example.com/mod\n", new String(zip.goMod(), StandardCharsets.UTF_8));
		assertEquals(3, zip.files());
		assertNull(GoModule.readZip(this.zip(Map.of("example.com/mod@v1.0.0/mod.go", "package mod\n")), "example.com/mod", "v1.0.0").goMod(), "a module without go.mod");
	}
	
	@Test
	void rejectsInvalidModuleZips() throws Exception {
		this.assertInvalidZip("does not have the prefix", Map.of("example.com/other@v1.0.0/go.mod", "module example.com/other\n"));
		this.assertInvalidZip("does not have the prefix", Map.of("example.com/mod@v1.0.1/go.mod", "module example.com/mod\n"));
		this.assertInvalidZip("not clean", Map.of("example.com/mod@v1.0.0/a/../b.go", "package b\n"));
		this.assertInvalidZip("invalid char", Map.of("example.com/mod@v1.0.0/a*b.go", "package b\n"));
		this.assertInvalidZip("reserved", Map.of("example.com/mod@v1.0.0/aux.go", "package b\n"));
		this.assertInvalidZip("twice", Map.of("example.com/mod@v1.0.0/a.go", "package a\n", "example.com/mod@v1.0.0/A.go", "package a\n"));
		Path broken = Files.writeString(this.directory.resolve("broken.zip"), "not a zip");
		assertThrows(InvalidModuleException.class, () -> GoModule.readZip(broken, "example.com/mod", "v1.0.0"));
	}
	
	@Test
	void parsesProxyPaths() {
		GoHandler.Target list = GoHandler.parse("github.com/!azure/sdk/@v/list");
		assertEquals(new GoHandler.Target("github.com/Azure/sdk", GoHandler.Endpoint.LIST, null), list);
		assertEquals(new GoHandler.Target("example.com/mod", GoHandler.Endpoint.ZIP, "v1.0.0-RC1"), GoHandler.parse("example.com/mod/@v/v1.0.0-!r!c1.zip"));
		assertEquals(new GoHandler.Target("example.com/mod", GoHandler.Endpoint.INFO, "master"), GoHandler.parse("example.com/mod/@v/master.info"));
		assertEquals(new GoHandler.Target("example.com/mod", GoHandler.Endpoint.LATEST, null), GoHandler.parse("example.com/mod/@latest"));
		assertEquals(new GoHandler.Target("example.com/mod", GoHandler.Endpoint.VERSION, "v1.0.0"), GoHandler.parse("example.com/mod/@v/v1.0.0"));
		assertNull(GoHandler.parse("example.com/Mod/@v/list"), "an unescaped upper case letter");
		assertNull(GoHandler.parse("example.com/mod/@v/"));
		assertNull(GoHandler.parse("example.com/mod"));
		assertNull(GoHandler.parse("@v/list"));
	}
	
	@Test
	void parsesVersionListsAndInfos() throws InvalidModuleException {
		assertEquals(List.of("v1.0.0", "v1.1.0"), GoHandler.parseList("v1.0.0\nv1.1.0 2026-01-01T00:00:00Z\n\nmaster\nv1.0.0\n"));
		assertEquals("v1.0.0", GoHandler.infoVersion("{\"Version\":\"v1.0.0\",\"Time\":\"2026-01-01T00:00:00Z\"}"));
		assertThrows(IllegalArgumentException.class, () -> GoHandler.infoVersion("{\"Version\":\"master\"}"));
		assertThrows(IllegalArgumentException.class, () -> GoHandler.infoVersion("not json"));
		assertEquals("2026-01-01T12:00:00Z", GoHandler.info("v1.0.0", "{\"Time\":\"2026-01-01T13:00:00+01:00\",\"Origin\":{\"VCS\":\"git\"}}".getBytes(StandardCharsets.UTF_8)).get("Time").asString());
		assertEquals("git", GoHandler.info("v1.0.0", "{\"Origin\":{\"VCS\":\"git\"}}".getBytes(StandardCharsets.UTF_8)).get("Origin").get("VCS").asString());
		assertThrows(InvalidModuleException.class, () -> GoHandler.info("v1.0.0", "{\"Version\":\"v1.0.1\"}".getBytes(StandardCharsets.UTF_8)));
		assertThrows(InvalidModuleException.class, () -> GoHandler.info("v1.0.0", "{\"Time\":\"yesterday\"}".getBytes(StandardCharsets.UTF_8)));
	}
}
