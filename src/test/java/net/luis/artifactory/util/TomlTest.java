package net.luis.artifactory.util;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the TOML parser with the constructs {@code cargo package} writes into the normalized {@code Cargo.toml} of a crate.<br>
 */
class TomlTest {
	
	@Test
	void parsesTablesAndValues() {
		ObjectNode document = Toml.parse("""
			# A comment
			[package]
			name = "demo" # trailing comment
			version = '0.1.0'
			edition = "2021"
			publish = false
			authors = [
			    "A <a@example.com>",
			    "B",
			]
			build = 1_000
			ratio = 0.5
			hex = 0xff
			
			[package.metadata.docs]
			all-features = true
			""");
		JsonNode pkg = document.get("package");
		assertEquals("demo", pkg.get("name").asString());
		assertEquals("0.1.0", pkg.get("version").asString());
		assertFalse(pkg.get("publish").asBoolean());
		assertEquals(2, pkg.get("authors").size());
		assertEquals(1000, pkg.get("build").asLong());
		assertEquals(0.5, pkg.get("ratio").asDouble());
		assertEquals(255, pkg.get("hex").asLong());
		assertTrue(pkg.get("metadata").get("docs").get("all-features").asBoolean());
	}
	
	@Test
	void parsesQuotedDottedKeysAndInlineTables() {
		ObjectNode document = Toml.parse("""
			[target."cfg(unix)".dependencies.libc]
			version = "0.2"
			
			[target.'cfg(windows)'.dependencies]
			winapi = { version = "0.3", features = ["std"], default-features = false }
			
			[dependencies]
			serde.version = "1"
			""");
		assertEquals("0.2", document.get("target").get("cfg(unix)").get("dependencies").get("libc").get("version").asString());
		JsonNode winapi = document.get("target").get("cfg(windows)").get("dependencies").get("winapi");
		assertEquals("std", winapi.get("features").get(0).asString());
		assertFalse(winapi.get("default-features").asBoolean());
		assertEquals("1", document.get("dependencies").get("serde").get("version").asString());
	}
	
	@Test
	void parsesStringsAndArraysOfTables() {
		ObjectNode document = Toml.parse("""
			description = \"\"\"
			First line
			second \\
			    continued\"\"\"
			literal = '''C:\\path'''
			escaped = "tab\\tquote\\" \\u00e9"
			
			[[bin]]
			name = "one"
			
			[[bin]]
			name = "two"
			""");
		assertEquals("First line\nsecond continued", document.get("description").asString());
		assertEquals("C:\\path", document.get("literal").asString());
		assertEquals("tab\tquote\" \u00e9", document.get("escaped").asString());
		assertEquals("two", document.get("bin").get(1).get("name").asString());
	}
	
	@Test
	void rejectsInvalidDocuments() {
		assertThrows(IllegalArgumentException.class, () -> Toml.parse("name = \"unterminated"));
		assertThrows(IllegalArgumentException.class, () -> Toml.parse("name = "));
		assertThrows(IllegalArgumentException.class, () -> Toml.parse("[package\nname = 1"));
		assertThrows(IllegalArgumentException.class, () -> Toml.parse("a = 1 b = 2"));
	}
}
