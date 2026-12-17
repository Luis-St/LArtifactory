package net.luis.artifactory.handler.format;

import net.luis.artifactory.repository.DocumentService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks how README and LICENSE files are recognized and read, the core metadata of Python distributions and the publish metadata of crates.<br>
 */
class PackageDocumentsTest {
	
	@Test
	void ranksReadmeAndLicenseNames() {
		assertTrue(PackageDocuments.readmeRank("README.md") < PackageDocuments.readmeRank("README.txt"));
		assertTrue(PackageDocuments.readmeRank("readme.md") < PackageDocuments.readmeRank("README"));
		assertTrue(PackageDocuments.readmeRank("README.rst") >= 0);
		assertTrue(PackageDocuments.readmeRank("README.Debian") >= 0);
		assertEquals(-1, PackageDocuments.readmeRank("readme-old.md"));
		assertEquals(-1, PackageDocuments.readmeRank("NOTES.md"));
		assertTrue(PackageDocuments.licenseRank("LICENSE.md") < PackageDocuments.licenseRank("LICENSE"));
		assertTrue(PackageDocuments.licenseRank("LICENSE") < PackageDocuments.licenseRank("COPYING"));
		assertTrue(PackageDocuments.licenseRank("LICENSE-MIT") >= 0);
		assertTrue(PackageDocuments.licenseRank("licence.txt") >= 0);
		assertEquals(-1, PackageDocuments.licenseRank("LICENSE.png"));
		assertEquals(-1, PackageDocuments.licenseRank("license-checker.js"));
	}
	
	@Test
	void readsTextAndCutsOffLongDocuments() {
		DocumentService.Document markdown = PackageDocuments.document("pkg/README.md", "# Title".getBytes(StandardCharsets.UTF_8), null);
		assertEquals("README.md", markdown.name());
		assertEquals(PackageDocuments.MARKDOWN, markdown.format());
		assertFalse(markdown.truncated());
		assertEquals(PackageDocuments.TEXT, PackageDocuments.document("README.rst", "Title\n=====".getBytes(StandardCharsets.UTF_8), null).format());
		
		byte[] long_ = "a".repeat(PackageDocuments.MAX_SIZE + 10).getBytes(StandardCharsets.UTF_8);
		DocumentService.Document cut = PackageDocuments.document("LICENSE", long_, null);
		assertTrue(cut.truncated());
		assertEquals(PackageDocuments.MAX_SIZE, cut.content().length());
		assertNull(PackageDocuments.document("README", new byte[] { 'a', 0, 'b' }, null), "a binary file");
		assertNull(PackageDocuments.document("README", "  \n".getBytes(StandardCharsets.UTF_8), null), "an empty file");
		assertEquals("caf\u00e9", PackageDocuments.document("README", new byte[] { 'c', 'a', 'f', (byte) 0xe9 }, null).content(), "a Latin-1 file");
	}
	
	@Test
	void rendersAMarkdownCopyrightOfADebianPackageAsMarkdown() {
		DocumentService.Document markdown = PackageDocuments.copyright("usr/share/doc/demo/copyright", "# MIT License\n\n## Permissions\n\nText".getBytes(StandardCharsets.UTF_8));
		assertEquals("copyright", markdown.name());
		assertEquals(PackageDocuments.MARKDOWN, markdown.format());
		String dep5 = "Format: https://www.debian.org/doc/packaging-manuals/copyright-format/1.0/\nUpstream-Name: demo\n\nFiles: *\nLicense: MIT\n # not a heading\n";
		assertEquals(PackageDocuments.TEXT, PackageDocuments.copyright("copyright", dep5.getBytes(StandardCharsets.UTF_8)).format(), "a machine-readable copyright");
		assertEquals(PackageDocuments.TEXT, PackageDocuments.copyright("copyright", "Copyright 2024 Jane\n\n#include is not a heading".getBytes(StandardCharsets.UTF_8)).format(), "a free form copyright");
		assertNull(PackageDocuments.copyright("copyright", "  \n".getBytes(StandardCharsets.UTF_8)), "an empty copyright");
	}
	
	@Test
	void parsesCoreMetadata() {
		PythonMetadata metadata = PythonMetadata.parse("Metadata-Version: 2.1\nName: demo\nVersion: 1.0\nLicense: UNKNOWN\nClassifier: A\nClassifier: B\n"
			+ "Description-Content-Type: text/markdown; charset=UTF-8\n\n# Demo\n\nBody\n");
		assertEquals("demo", metadata.get("name"));
		assertNull(metadata.get("License"), "UNKNOWN is a missing value");
		assertEquals(2, metadata.fields().get("Classifier").size());
		assertTrue(metadata.isMarkdown());
		assertEquals("# Demo\n\nBody", metadata.description());
		
		PythonMetadata legacy = PythonMetadata.parse("Metadata-Version: 1.1\nName: old\nDescription: First\n        |second\nPlatform: any\n");
		assertEquals("First\nsecond", legacy.description());
		assertFalse(legacy.isMarkdown());
	}
	
	@Test
	void buildsThePublishMetadataOfACargoManifest() {
		ObjectNode manifest = net.luis.artifactory.util.Toml.parse("""
			[package]
			name = "demo"
			version = "1.0.0"
			rust-version = "1.70"
			links = "z"
			
			[dependencies]
			serde = "1"
			rand_core = { version = "0.6", package = "rand-core", optional = true }
			local = { path = "../local" }
			
			[dependencies.other]
			version = "2"
			registry-index = "sparse+https://example.com/index/"
			
			[build-dependencies]
			cc = "1"
			
			[features]
			std = ["dep:rand_core"]
			""");
		JsonNode payload = CargoHandler.payloadOf(manifest);
		assertEquals("demo", payload.get("name").asString());
		assertEquals("1.70", payload.get("rust_version").asString());
		assertEquals("z", payload.get("links").asString());
		Map<String, JsonNode> deps = new HashMap<>();
		payload.get("deps").forEach(dep -> deps.put(dep.has("explicit_name_in_toml") ? dep.get("explicit_name_in_toml").asString() : dep.get("name").asString(), dep));
		assertEquals(4, deps.size(), "the path dependency is left out");
		assertEquals("rand-core", deps.get("rand_core").get("name").asString());
		assertTrue(deps.get("rand_core").get("optional").asBoolean());
		assertEquals("sparse+https://example.com/index/", deps.get("other").get("registry").asString());
		assertEquals("build", deps.get("cc").get("kind").asString());
		assertEquals("dep:rand_core", payload.get("features").get("std").get(0).asString());
	}
}
