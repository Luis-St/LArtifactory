package net.luis.artifactory.repository;

import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class MutableTagsTest {
	
	private static boolean matches(String stored, String tag) {
		return MutableTags.parse(stored).matches(tag);
	}
	
	@Test
	void literalPatternMatchesOnlyTheExactTag() {
		assertTrue(matches("latest", "latest"));
		assertFalse(matches("latest", "latest2"));
		assertFalse(matches("latest", "Latest"));
		assertFalse(matches("1.0", "1x0"), "a dot matches literally");
	}
	
	@Test
	void wildcardsMatchAnyCharactersOrOne() {
		assertTrue(matches("*-dev", "feature-dev"));
		assertTrue(matches("*-dev", "-dev"));
		assertFalse(matches("*-dev", "feature-dev2"));
		assertTrue(matches("v?", "v1"));
		assertFalse(matches("v?", "v12"));
	}
	
	@Test
	void anyStoredPatternMatches() {
		MutableTags tags = MutableTags.parse("latest\nnightly\n*-snapshot");
		assertEquals(List.of("latest", "nightly", "*-snapshot"), tags.patterns());
		assertTrue(tags.matches("nightly"));
		assertTrue(tags.matches("1.0-snapshot"));
		assertFalse(tags.matches("1.0"));
	}
	
	@Test
	void noPatternsMatchNothing() {
		assertFalse(matches(null, "latest"));
		assertFalse(matches("", "latest"));
		assertTrue(MutableTags.parse(null).patterns().isEmpty());
	}
	
	@Test
	void validateStripsAndDropsEmptyAndDuplicatePatterns() {
		assertEquals(List.of("latest", "*-dev"), MutableTags.validate(Arrays.asList(" latest ", "", null, "*-dev", "latest")));
		assertEquals(List.of(), MutableTags.validate(null));
	}
	
	@Test
	void validateRejectsCharactersNoTagCanContain() {
		assertThrows(IllegalArgumentException.class, () -> MutableTags.validate(List.of("team/latest")));
		assertThrows(IllegalArgumentException.class, () -> MutableTags.validate(List.of("la test")));
		assertThrows(IllegalArgumentException.class, () -> MutableTags.validate(List.of("[a-z]")));
	}
	
	@Test
	void validateRejectsTooManyOrTooLongPatterns() {
		assertThrows(IllegalArgumentException.class, () -> MutableTags.validate(List.of("a".repeat(MutableTags.MAX_LENGTH + 1))));
		List<String> many = new ArrayList<>();
		for (int i = 0; i <= MutableTags.MAX_PATTERNS; i++) {
			many.add("tag" + i);
		}
		assertThrows(IllegalArgumentException.class, () -> MutableTags.validate(many));
	}
	
	@Test
	void formatAndParseRoundTrip() {
		assertNull(MutableTags.format(List.of()));
		List<String> patterns = List.of("latest", "*-dev");
		assertEquals(patterns, MutableTags.parse(MutableTags.format(patterns)).patterns());
	}
}
