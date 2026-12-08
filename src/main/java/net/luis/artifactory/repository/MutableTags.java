package net.luis.artifactory.repository;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.regex.Pattern;

/**
 * The tag patterns of an OCI repository whose tags can be moved to another manifest although the repository does not allow redeploys.<br>
 * <p>
 *     A floating tag like {@code latest} or {@code nightly} is meant to move with every push, while a release tag like {@code 1.2.3} should never change.
 *     With the patterns a repository keeps its releases immutable and still accepts new pushes of its floating tags.
 *     {@code *} matches any characters and {@code ?} one character, everything else matches literally and case sensitive like the tags themselves.
 * </p>
 * <p>
 *     The patterns are stored in one column, separated by line breaks, because they are only ever read and written together with their repository.
 * </p>
 */
public final class MutableTags {

	public static final int MAX_PATTERNS = 32;
	public static final int MAX_LENGTH = 128;
	// The characters of an OCI tag ([a-zA-Z0-9_][a-zA-Z0-9._-]{0,127}) and the two wildcards
	private static final Pattern ALLOWED = Pattern.compile("[a-zA-Z0-9._*?-]+");
	private static final MutableTags NONE = new MutableTags(List.of(), List.of());

	private final List<String> patterns;
	private final List<Pattern> regexes;

	private MutableTags(@NonNull List<String> patterns, @NonNull List<Pattern> regexes) {
		this.patterns = patterns;
		this.regexes = regexes;
	}

	/**
	 * Validates the patterns as entered and returns them without surrounding whitespace, empty entries and duplicates.<br>
	 *
	 * @throws IllegalArgumentException If there are too many patterns or a pattern is too long or contains a character no tag can contain
	 */
	@NonNull
	public static List<String> validate(@Nullable List<String> patterns) {
		if (patterns == null) {
			return List.of();
		}
		Set<String> result = new LinkedHashSet<>();
		for (String pattern : patterns) {
			String value = pattern == null ? "" : pattern.strip();
			if (value.isEmpty()) {
				continue;
			}
			if (value.length() > MAX_LENGTH) {
				throw new IllegalArgumentException("A mutable tag pattern must have at most " + MAX_LENGTH + " characters");
			}
			if (!ALLOWED.matcher(value).matches()) {
				throw new IllegalArgumentException("Invalid mutable tag pattern " + value + ", allowed are the characters of a tag (a-z, A-Z, 0-9, '.', '_', '-') and the wildcards '*' and '?'");
			}
			result.add(value);
		}
		if (result.size() > MAX_PATTERNS) {
			throw new IllegalArgumentException("A repository can have at most " + MAX_PATTERNS + " mutable tag patterns");
		}
		return List.copyOf(result);
	}

	/**
	 * The stored form of validated patterns, null for none.<br>
	 */
	@Nullable
	public static String format(@NonNull List<String> patterns) {
		return patterns.isEmpty() ? null : String.join("\n", patterns);
	}

	/**
	 * The patterns of a stored value, a stored value is not validated again.<br>
	 */
	@NonNull
	public static MutableTags parse(@Nullable String stored) {
		if (stored == null || stored.isBlank()) {
			return NONE;
		}
		List<String> patterns = new ArrayList<>();
		List<Pattern> regexes = new ArrayList<>();
		for (String line : stored.split("\n")) {
			String pattern = line.strip();
			if (!pattern.isEmpty()) {
				patterns.add(pattern);
				regexes.add(Pattern.compile(toRegex(pattern)));
			}
		}
		return new MutableTags(List.copyOf(patterns), List.copyOf(regexes));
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
	 * Whether the tag matches one of the patterns and can therefore be moved to another manifest.<br>
	 */
	public boolean matches(@NonNull String tag) {
		for (Pattern regex : this.regexes) {
			if (regex.matcher(tag).matches()) {
				return true;
			}
		}
		return false;
	}
}
