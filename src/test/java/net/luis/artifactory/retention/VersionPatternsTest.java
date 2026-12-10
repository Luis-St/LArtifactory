package net.luis.artifactory.retention;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VersionPatternsTest {
	
	@Test
	void patternsAreSeparatedByCommasOrLineBreaks() {
		VersionPatterns patterns = VersionPatterns.parse(" 1.*, *-lts\n2.0.?,, 1.* ");
		assertEquals(List.of("1.*", "*-lts", "2.0.?"), patterns.patterns(), "empty entries and duplicates are dropped");
		assertTrue(patterns.matches("1.4.2"));
		assertTrue(patterns.matches("3.0.0-lts"));
		assertTrue(patterns.matches("2.0.1"));
		assertFalse(patterns.matches("2.0.10"), "? matches exactly one character");
		assertFalse(patterns.matches("11.0"), "patterns match the whole version");
		assertFalse(VersionPatterns.parse("1.0").matches("1x0"), "a dot matches literally");
		assertSame(VersionPatterns.NONE, VersionPatterns.parse("  "));
		assertSame(VersionPatterns.NONE, VersionPatterns.parse(null));
	}
	
	@Test
	void invalidPatternsAreRejected() {
		assertThrows(IllegalArgumentException.class, () -> VersionPatterns.parse("1.0 2.0"));
		assertThrows(IllegalArgumentException.class, () -> VersionPatterns.parse("x".repeat(VersionPatterns.MAX_LENGTH + 1)));
		assertThrows(IllegalArgumentException.class, () -> VersionPatterns.parse(String.join(",", java.util.stream.IntStream.range(0, VersionPatterns.MAX_PATTERNS + 1).mapToObj(i -> i + ".*").toList())));
		assertEquals("1.*", VersionPatterns.validate("1.*"));
	}
}
