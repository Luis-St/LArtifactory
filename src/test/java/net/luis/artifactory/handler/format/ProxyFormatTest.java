package net.luis.artifactory.handler.format;

import net.luis.artifactory.util.Json;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the parsing, rewriting and merging of upstream metadata by the remote and virtual repositories of the package formats.<br>
 */
class ProxyFormatTest {
	
	@Test
	void npmPackumentsMergeFirstMemberWins() {
		ObjectNode local = (ObjectNode) Json.parse("{\"name\":\"a\",\"description\":\"local\",\"dist-tags\":{\"latest\":\"1.0.0\"},\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\",\"dist\":{\"shasum\":\"local\"}}},"
			+ "\"time\":{\"created\":\"2026-02-01T00:00:00Z\",\"modified\":\"2026-02-01T00:00:00Z\",\"1.0.0\":\"2026-02-01T00:00:00Z\"}}");
		ObjectNode remote = (ObjectNode) Json.parse("{\"name\":\"a\",\"description\":\"remote\",\"dist-tags\":{\"latest\":\"2.0.0\",\"next\":\"3.0.0-rc.1\"},\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\",\"dist\":{\"shasum\":\"remote\"}},"
			+ "\"2.0.0\":{\"version\":\"2.0.0\"},\"3.0.0-rc.1\":{\"version\":\"3.0.0-rc.1\"}},\"time\":{\"created\":\"2025-01-01T00:00:00Z\",\"modified\":\"2026-03-01T00:00:00Z\"}}");
		ObjectNode merged = NpmHandler.mergePackuments("a", List.of(local, remote));
		assertEquals(List.of("1.0.0", "2.0.0", "3.0.0-rc.1"), List.copyOf(merged.get("versions").propertyNames()));
		assertEquals("local", merged.get("versions").get("1.0.0").get("dist").get("shasum").asString(), "the first member wins per version");
		assertEquals("1.0.0", merged.get("dist-tags").get("latest").asString(), "the tag of the first member that has it");
		assertEquals("3.0.0-rc.1", merged.get("dist-tags").get("next").asString());
		assertEquals("local", merged.get("description").asString());
		assertEquals("2025-01-01T00:00:00Z", merged.get("time").get("created").asString());
		assertEquals("2026-03-01T00:00:00Z", merged.get("time").get("modified").asString());
	}
	
	@Test
	void npmAbbreviatedPackument() {
		ObjectNode packument = (ObjectNode) Json.parse("{\"name\":\"a\",\"readme\":\"long\",\"dist-tags\":{\"latest\":\"1.0.0\"},\"time\":{\"modified\":\"2026-01-01T00:00:00Z\"},"
			+ "\"versions\":{\"1.0.0\":{\"name\":\"a\",\"version\":\"1.0.0\",\"readme\":\"long\",\"dependencies\":{\"b\":\"^1\"},\"dist\":{\"tarball\":\"t\"}}}}");
		ObjectNode abbreviated = NpmHandler.abbreviate(packument);
		assertFalse(abbreviated.has("readme"));
		assertEquals("2026-01-01T00:00:00Z", abbreviated.get("modified").asString());
		assertFalse(abbreviated.get("versions").get("1.0.0").has("readme"));
		assertEquals("^1", abbreviated.get("versions").get("1.0.0").get("dependencies").get("b").asString());
		assertEquals("t", abbreviated.get("versions").get("1.0.0").get("dist").get("tarball").asString());
	}
	
	@Test
	void npmTarballFile() {
		assertEquals("left-pad-1.3.0.tgz", NpmHandler.tarballFile("https://registry.npmjs.org/left-pad/-/left-pad-1.3.0.tgz"));
		assertEquals("node-22.0.0.tgz", NpmHandler.tarballFile("https://registry.npmjs.org/@types/node/-/node-22.0.0.tgz"));
		assertNull(NpmHandler.tarballFile("https://registry.npmjs.org/left-pad/-/"));
		assertNull(NpmHandler.tarballFile("https://example.com/download?id=1"));
	}
	
	@Test
	void pypiHtmlProjectPage() {
		String html = "<html><body><a href=\"https://files.example.com/p/demo_pkg-1.0-py3-none-any.whl#sha256=" + "a".repeat(64) + "\" data-requires-python=\"&gt;=3.8\">demo_pkg-1.0-py3-none-any.whl</a>"
			+ "<a href='../../files/demo-pkg-0.9.tar.gz' data-yanked=\"broken build\">demo-pkg-0.9.tar.gz</a><a href=\"javascript:alert(1)\">x-1.0.tar.gz</a></body></html>";
		List<PypiHandler.DistributionFile> files = PypiHandler.parseProjectPage(html, "text/html", URI.create("https://index.example.com/simple/demo-pkg/"));
		assertEquals(2, files.size(), "a link that is no http url is dropped");
		assertEquals("https://files.example.com/p/demo_pkg-1.0-py3-none-any.whl", files.get(0).url());
		assertEquals(Map.of("sha256", "a".repeat(64)), files.get(0).hashes());
		assertEquals(">=3.8", files.get(0).requiresPython());
		assertNull(files.get(0).yanked());
		assertEquals("1.0", files.get(0).version());
		assertEquals("https://index.example.com/files/demo-pkg-0.9.tar.gz", files.get(1).url(), "relative links resolve against the page");
		assertEquals("broken build", files.get(1).yanked());
		assertEquals("0.9", files.get(1).version());
	}
	
	@Test
	void pypiJsonProjectPage() {
		String json = "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"demo\",\"files\":[{\"filename\":\"demo-2.0.tar.gz\",\"url\":\"/f/demo-2.0.tar.gz\",\"hashes\":{\"sha256\":\"" + "B".repeat(64) + "\"},"
			+ "\"size\":12,\"yanked\":true},{\"filename\":\"../evil\",\"url\":\"/f/evil\",\"hashes\":{}}]}";
		List<PypiHandler.DistributionFile> files = PypiHandler.parseProjectPage(json, "application/vnd.pypi.simple.v1+json", URI.create("https://index.example.com/simple/demo/"));
		assertEquals(1, files.size(), "an invalid file name is dropped");
		assertEquals("https://index.example.com/f/demo-2.0.tar.gz", files.getFirst().url());
		assertEquals("b".repeat(64), files.getFirst().hashes().get("sha256"));
		assertEquals(12L, files.getFirst().size());
		assertEquals("", files.getFirst().yanked());
	}
	
	@Test
	void pypiFileVersionsAndIndexUrl() {
		assertEquals("1.0rc1", PypiHandler.fileVersion("Demo-1.0RC1.zip"));
		assertEquals("2.1", PypiHandler.fileVersion("demo_pkg-2.1-py3-none-any.whl"));
		assertNull(PypiHandler.fileVersion("demo.exe"));
		assertEquals("https://pypi.org/simple", PypiHandler.indexUrl("https://pypi.org"));
		assertEquals("https://pypi.org/simple", PypiHandler.indexUrl("https://pypi.org/simple"));
		assertEquals("https://host/root/pypi/+simple", PypiHandler.indexUrl("https://host/root/pypi/+simple"));
		assertEquals("<a & 'b'>", PypiHandler.unescapeHtml("&lt;a &amp; &#39;b&#x27;&gt;"));
	}
	
	@Test
	void nugetUrlsAreRewritten() {
		ObjectNode node = (ObjectNode) Json.parse("{\"@id\":\"https://up/reg/a/index.json\",\"items\":[{\"packageContent\":\"https://up/flat/a/1.0.0/a.1.0.0.nupkg\",\"catalogEntry\":{\"@id\":\"https://up/catalog/a.json\"}}],\"tags\":[\"https://up/flat/x\"]}");
		NugetHandler.rewrite(node, Map.of("https://up/reg/", "https://me/v3/registration/", "https://up/flat/", "https://me/v3-flatcontainer/"));
		assertEquals("https://me/v3/registration/a/index.json", node.get("@id").asString());
		assertEquals("https://me/v3-flatcontainer/a/1.0.0/a.1.0.0.nupkg", node.get("items").get(0).get("packageContent").asString());
		assertEquals("https://up/catalog/a.json", node.get("items").get(0).get("catalogEntry").get("@id").asString(), "catalog urls stay");
		assertEquals("https://me/v3-flatcontainer/x", node.get("tags").get(0).asString());
	}
	
	@Test
	void cargoDownloadUrls() {
		assertEquals("https://static.crates.io/crates/serde/1.0.0/download", CargoHandler.downloadUrl("https://static.crates.io/crates", "serde", "1.0.0", "abc"));
		assertEquals("https://dl.example.com/Se/rd/serde/1.0.0/abc.crate", CargoHandler.downloadUrl("https://dl.example.com/{prefix}/{crate}/{version}/{sha256-checksum}.crate", "Serde", "1.0.0", "abc").replace("Serde/", "serde/"));
		assertEquals("https://dl.example.com/3/a/abc", CargoHandler.downloadUrl("https://dl.example.com/{lowerprefix}/{crate}", "abc", "1.0.0", "x"));
		assertEquals(2, CargoHandler.parseIndexFile("{\"name\":\"a\",\"vers\":\"0.1.0\"}\nnot json\n{\"name\":\"a\",\"vers\":\"0.2.0\"}\n\n").size());
	}
}
