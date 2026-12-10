package net.luis.artifactory.retention;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.regex.Pattern;

/**
 * A list of glob patterns of versions that a retention policy always keeps, e.g. {@code 1.*, *-lts}.<br>
 * <p>
 *     {@code *} matches any characters and {@code ?} one character, everything else matches literally and case sensitive, like the mutable tag patterns of OCI repositories.
 *     The patterns are separated by commas or line breaks, because no version of a supported format contains a comma or whitespace.
 * </p>
 */
public final class VersionPatterns {

	public static final int MAX_PATTERNS = 32;
	public static final int MAX_LENGTH = 128;
	public static final VersionPatterns NONE = new VersionPatterns(List.of(), List.of());
	private static final Pattern SEPARATOR = Pattern.compile("[,\\n]");
	private static final Pattern WHITESPACE = Pattern.compile(".*\\s.*");

	private final List<String> patterns;
	private final List<Pattern> regexes;

	private VersionPatterns(@NonNull List<String> patterns, @NonNull List<Pattern> regexes) {
		this.patterns = patterns;
		this.regexes = regexes;
	}

	/**
	 * Parses and validates the patterns as entered, empty entries and duplicates are dropped.<br>
	 *
	 * @param text The patterns separated by commas or line breaks, null or blank for none
	 * @throws IllegalArgumentException If there are too many patterns, a pattern is too long or contains whitespace
	 */
	@NonNull
	public static VersionPatterns parse(@Nullable String text) {
		if (text == null || text.isBlank()) {
			return NONE;
		}
		Set<String> patterns = new LinkedHashSet<>();
		for (String part : SEPARATOR.split(text)) {
			String pattern = part.strip();
			if (pattern.isEmpty()) {
				continue;
			}
			if (pattern.length() > MAX_LENGTH) {
				throw new IllegalArgumentException("must not contain a version pattern longer than " + MAX_LENGTH + " characters");
			}
			if (WHITESPACE.matcher(pattern).matches()) {
				throw new IllegalArgumentException("must separate the version patterns with commas, '" + pattern + "' contains whitespace");
			}
			patterns.add(pattern);
		}
		if (patterns.size() > MAX_PATTERNS) {
			throw new IllegalArgumentException("must have at most " + MAX_PATTERNS + " version patterns");
		}
		List<Pattern> regexes = new ArrayList<>();
		patterns.forEach(pattern -> regexes.add(Pattern.compile(toRegex(pattern))));
		return new VersionPatterns(List.copyOf(patterns), List.copyOf(regexes));
	}

	/**
	 * Validates the patterns as the check of a text setting.<br>
	 *
	 * @return The text as entered
	 * @throws IllegalArgumentException If the patterns are not valid
	 */
	@NonNull
	public static String validate(@NonNull String text) {
		parse(text);
		return text;
	}

	@NonNull
	private static String toRegex(@NonNull String pattern) {
		StringBuilder regex = new StringBuilder();
		StringBuilder literal = new StringBuilder();
		for (char c : pattern.toCharArray()) {
			if (c == '*' || c == '?') {
				if (!literal.isEmpty()) {
					regex.append(Pattern.quote(literal.toString()));
					literal.setLength(0);
				}
				regex.append(c == '*' ? ".*" : ".");
			} else {
				literal.append(c);
			}
		}
		if (!literal.isEmpty()) {
			regex.append(Pattern.quote(literal.toString()));
		}
		return regex.toString();
	}

	@NonNull
	public List<String> patterns() {
		return this.patterns;
	}

	/**
	 * Whether the version matches one of the patterns and is therefore always kept.<br>
	 */
	public boolean matches(@NonNull String version) {
		for (Pattern regex : this.regexes) {
			if (regex.matcher(version).matches()) {
				return true;
			}
		}
		return false;
	}

	@Override
	public boolean equals(Object o) {
		return o instanceof VersionPatterns other && this.patterns.equals(other.patterns);
	}

	@Override
	public int hashCode() {
		return this.patterns.hashCode();
	}

	@Override
	public String toString() {
		return String.join(", ", this.patterns);
	}
}
