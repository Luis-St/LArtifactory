package net.luis.artifactory.auth;

import net.luis.artifactory.repository.RepositoryType;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A pattern that restricts a grant to a part of a repository, matched against the subject of a request.<br>
 * <p>
 *     The subject is the package name for the types with package names (npm, PyPI, NuGet, Cargo, OCI images, Debian packages and Go modules),
 *     a grant then covers a package with all of its versions, files and tags. Maven and generic repositories are path based,
 *     their subject is the path of a file below the repository, which also covers a remote or virtual repository and generated
 *     content like {@code maven-metadata.xml}. A checksum sidecar of Maven has the subject of the file it belongs to.
 * </p>
 * <p>
 *     {@code *} matches any characters except {@code /}, {@code **} any characters including {@code /} and {@code ?} one character except {@code /}.
 *     {@code a/**} also matches {@code a} itself and {@code a/**}{@code /b} also {@code a/b}. Everything else matches literally.
 *     Pattern and subject are normalized the way the format compares names: lower case for npm, NuGet, Cargo and Debian, the PEP 503 form for PyPI,
 *     and {@code _} equal to {@code -} for Cargo. Go module paths are case sensitive and are compared as they are. A Maven pattern without {@code /} is a group id with an optional {@code :artifactId},
 *     {@code com.example} covers everything below {@code com/example/} and {@code com.example:lib-*} the artifacts starting with {@code lib-} of that group.
 * </p>
 */
public final class AccessPattern {

	public static final int MAX_LENGTH = 256;
	private static final Pattern PYPI_SEPARATORS = Pattern.compile("[-_.]+");
	private static final Pattern MAVEN_CHECKSUM = Pattern.compile("\\.(?:sha1|md5|sha256|sha512)$", Pattern.CASE_INSENSITIVE);

	private final String source;
	private final RepositoryType type;
	private final Pattern regex;

	private AccessPattern(@NonNull String source, @NonNull RepositoryType type, @NonNull Pattern regex) {
		this.source = source;
		this.type = type;
		this.regex = regex;
	}

	/**
	 * Validates a pattern as entered and returns its stored form.<br>
	 *
	 * @return The pattern without surrounding whitespace, empty for a grant on the whole repository
	 * @throws IllegalArgumentException If the pattern is too long, contains whitespace or control characters or starts with a slash
	 */
	@NonNull
	public static String validate(@Nullable String pattern) {
		String value = pattern == null ? "" : pattern.strip();
		if (value.length() > MAX_LENGTH) {
			throw new IllegalArgumentException("pattern must have at most " + MAX_LENGTH + " characters");
		}
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (Character.isWhitespace(c) || Character.isISOControl(c) || c == '\\') {
				throw new IllegalArgumentException("pattern must not contain whitespace, control characters or backslashes");
			}
		}
		if (value.startsWith("/")) {
			throw new IllegalArgumentException("pattern is relative to the repository and must not start with a slash");
		}
		return value;
	}

	/**
	 * Compiles a validated pattern for a repository type.<br>
	 */
	@NonNull
	public static AccessPattern compile(@NonNull RepositoryType type, @NonNull String pattern) {
		Objects.requireNonNull(type, "Type must not be null");
		Objects.requireNonNull(pattern, "Pattern must not be null");
		String glob = type == RepositoryType.MAVEN && !pattern.contains("/") ? mavenCoordinates(pattern) : normalize(type, pattern);
		return new AccessPattern(pattern, type, Pattern.compile(toRegex(glob)));
	}

	/**
	 * Whether the subjects of the type are paths, otherwise they are package names.<br>
	 */
	public static boolean pathBased(@NonNull RepositoryType type) {
		return type == RepositoryType.MAVEN || type == RepositoryType.GENERIC;
	}

	/**
	 * Normalizes a name (or the literal parts of a pattern) the way the format compares names.<br>
	 */
	@NonNull
	public static String normalize(@NonNull RepositoryType type, @NonNull String value) {
		return switch (type) {
			case MAVEN, GENERIC, OCI, GO -> value;
			case NPM, NUGET, DEBIAN -> value.toLowerCase(Locale.ROOT);
			case PYPI -> PYPI_SEPARATORS.matcher(value).replaceAll("-").toLowerCase(Locale.ROOT);
			case CARGO -> value.toLowerCase(Locale.ROOT).replace('_', '-');
		};
	}

	/**
	 * Normalizes the subject of a request, a checksum sidecar of Maven has the subject of the file it belongs to.<br>
	 */
	@NonNull
	public static String subject(@NonNull RepositoryType type, @NonNull String value) {
		return type == RepositoryType.MAVEN ? MAVEN_CHECKSUM.matcher(value).replaceFirst("") : normalize(type, value);
	}
	
	/**
	 * Returns the folder of a Maven package {@code groupId:artifactId}, e.g. {@code com/example/lib}.<br>
	 */
	@NonNull
	public static String mavenFolder(@NonNull String packageName) {
		int colon = packageName.lastIndexOf(':');
		if (colon < 0) {
			return packageName.replace('.', '/');
		}
		return packageName.substring(0, colon).replace('.', '/') + "/" + packageName.substring(colon + 1);
	}

	/**
	 * Converts the Maven shorthand {@code groupId[:artifactId]} into the path glob of everything below it.<br>
	 */
	@NonNull
	private static String mavenCoordinates(@NonNull String pattern) {
		int colon = pattern.indexOf(':');
		String group = (colon < 0 ? pattern : pattern.substring(0, colon)).replace('.', '/');
		return colon < 0 ? group + "/**" : group + "/" + pattern.substring(colon + 1) + "/**";
	}

	@NonNull
	private static String toRegex(@NonNull String glob) {
		StringBuilder regex = new StringBuilder();
		int i = 0;
		while (i < glob.length()) {
			if (glob.startsWith("/**", i) && i + 3 == glob.length()) {
				regex.append("(?:/.*)?");
				i += 3;
			} else if (glob.startsWith("**/", i) && (i == 0 || glob.charAt(i - 1) == '/')) {
				regex.append("(?:.*/)?");
				i += 3;
			} else if (glob.startsWith("**", i)) {
				regex.append(".*");
				i += 2;
			} else {
				char c = glob.charAt(i);
				if (c == '*') {
					regex.append("[^/]*");
				} else if (c == '?') {
					regex.append("[^/]");
				} else {
					regex.append(Pattern.quote(String.valueOf(c)));
				}
				i++;
			}
		}
		return regex.toString();
	}

	@NonNull
	public String source() {
		return this.source;
	}

	/**
	 * Whether the pattern matches the subject, which is normalized first.<br>
	 */
	public boolean matches(@NonNull String subject) {
		return this.regex.matcher(subject(this.type, subject)).matches();
	}

	/**
	 * Whether the pattern may match a subject that starts with the prefix, e.g. a file below a folder.<br>
	 * The answer can be true for a prefix below which nothing matches, but never false for one below which something does.<br>
	 */
	public boolean mayMatchBelow(@NonNull String prefix) {
		Matcher matcher = this.regex.matcher(normalize(this.type, prefix));
		return matcher.matches() || matcher.hitEnd();
	}

	@Override
	public String toString() {
		return this.source;
	}
}
