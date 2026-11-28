package net.luis.artifactory.handler.format;

import net.luis.artifactory.util.Versions;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipException;
import java.util.zip.ZipFile;

/**
 * Module paths, versions and module zips of the Go module system, following the rules of {@code golang.org/x/mod} as far as a server can check them.<br>
 * <p>
 *     Module paths and versions are case sensitive, the module proxy protocol escapes every upper case letter as {@code !} followed by the lower case letter,
 *     so a case insensitive file system or cache can store {@code github.com/Azure/x} and {@code github.com/azure/x} side by side.
 * </p>
 */
public final class GoModule {

	/**
	 * The limits of {@code golang.org/x/mod/zip}, the go command rejects larger zips and {@code go.mod} or {@code LICENSE} files.<br>
	 */
	public static final long MAX_ZIP_SIZE = 500L << 20;
	public static final long MAX_GO_MOD_SIZE = 16L << 20;
	public static final long MAX_LICENSE_SIZE = 16L << 20;
	/**
	 * The module path is the package name of a version and the version its version, these are the lengths of their columns.<br>
	 */
	public static final int MAX_PATH_LENGTH = 256;
	public static final int MAX_VERSION_LENGTH = 128;
	private static final String INCOMPATIBLE = "+incompatible";
	private static final Pattern VERSION = Pattern.compile("v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)(?:-([0-9A-Za-z-]+(?:\\.[0-9A-Za-z-]+)*))?(\\+incompatible)?");
	private static final Pattern PSEUDO_VERSION = Pattern.compile("v[0-9]+\\.(?:0\\.0-|[0-9]+\\.[0-9]+-(?:[^+]*\\.)?0\\.)[0-9]{14}-[A-Za-z0-9]+(?:\\+incompatible)?");
	private static final Pattern MAJOR_SUFFIX = Pattern.compile("v([0-9]+)");
	private static final Pattern GOPKG_SUFFIX = Pattern.compile("gopkg\\.in/.+\\.v(0|[1-9][0-9]*)(?:-unstable)?");
	private static final Set<String> WINDOWS_RESERVED = Set.of("CON", "PRN", "AUX", "NUL", "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
		"LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9");
	private static final String FILE_PUNCTUATION = "!#$%&()+,-.=@[]^_{}~ ";

	private GoModule() {}

	/**
	 * Escapes a module path or version for the module proxy protocol, every upper case letter becomes {@code !} and the lower case letter.<br>
	 */
	@NonNull
	public static String escape(@NonNull String value) {
		StringBuilder escaped = new StringBuilder(value.length() + 8);
		for (int i = 0; i < value.length(); i++) {
			char c = value.charAt(i);
			if (c >= 'A' && c <= 'Z') {
				escaped.append('!').append((char) (c + ('a' - 'A')));
			} else {
				escaped.append(c);
			}
		}
		return escaped.toString();
	}

	/**
	 * Reverses {@link #escape(String)}.<br>
	 *
	 * @return The module path or version, null if the value is not escaped correctly: an upper case letter or a {@code !} that is not followed by a lower case letter
	 */
	@Nullable
	public static String unescape(@NonNull String escaped) {
		StringBuilder value = new StringBuilder(escaped.length());
		for (int i = 0; i < escaped.length(); i++) {
			char c = escaped.charAt(i);
			if (c == '!') {
				if (i + 1 >= escaped.length() || escaped.charAt(i + 1) < 'a' || escaped.charAt(i + 1) > 'z') {
					return null;
				}
				value.append((char) (escaped.charAt(++i) - ('a' - 'A')));
			} else if (c >= 'A' && c <= 'Z') {
				return null;
			} else {
				value.append(c);
			}
		}
		return value.toString();
	}

	/**
	 * Whether the version is a canonical semantic version as the go command uses it: {@code vMAJOR.MINOR.PATCH}, an optional pre-release
	 * and no build metadata except {@code +incompatible}.<br>
	 */
	public static boolean isCanonicalVersion(@NonNull String version) {
		Matcher matcher = VERSION.matcher(version);
		if (version.length() > MAX_VERSION_LENGTH || !matcher.matches()) {
			return false;
		}
		String prerelease = matcher.group(4);
		if (prerelease != null) {
			for (String identifier : prerelease.split("\\.")) {
				// A numeric identifier has no leading zeros
				if (identifier.length() > 1 && identifier.startsWith("0") && identifier.chars().allMatch(Character::isDigit)) {
					return false;
				}
			}
		}
		return true;
	}

	/**
	 * Whether the version is a pseudo-version, which the go command generates for a commit without a tag, such as {@code v0.0.0-20260101120000-abcdef123456}.<br>
	 */
	public static boolean isPseudoVersion(@NonNull String version) {
		return isCanonicalVersion(version) && PSEUDO_VERSION.matcher(version).matches();
	}

	public static boolean isIncompatible(@NonNull String version) {
		return version.endsWith(INCOMPATIBLE);
	}

	/**
	 * Selects the version {@code @latest} resolves to, the way the go command selects it from a version list:
	 * the highest release, otherwise the highest pre-release, otherwise the highest pseudo-version.<br>
	 * A {@code +incompatible} version is only selected if no compatible version of the same kind exists,
	 * because a module that has a {@code go.mod} at its latest compatible version does not want the incompatible ones.<br>
	 *
	 * @return The version, null if no version is canonical
	 */
	@Nullable
	public static String latest(@NonNull Collection<String> versions) {
		List<String> valid = versions.stream().filter(GoModule::isCanonicalVersion).toList();
		List<String> tagged = valid.stream().filter(version -> !isPseudoVersion(version)).toList();
		List<String> releases = tagged.stream().filter(version -> !Versions.isPrerelease(version)).toList();
		for (List<String> candidates : List.of(releases, tagged, valid)) {
			if (candidates.isEmpty()) {
				continue;
			}
			List<String> compatible = candidates.stream().filter(version -> !isIncompatible(version)).toList();
			return (compatible.isEmpty() ? candidates : compatible).stream().max(Versions.GO).orElseThrow();
		}
		return null;
	}

	/**
	 * Checks a module path like {@code module.CheckPath} of {@code golang.org/x/mod}.<br>
	 * The elements consist of ASCII letters, digits and {@code -._~}, the first element is a lower case host name with a dot,
	 * and a major version suffix {@code /vN} has no leading zero and is at least {@code /v2}.<br>
	 *
	 * @throws InvalidModuleException If the path is not a valid module path
	 */
	public static void checkModulePath(@NonNull String path) throws InvalidModuleException {
		if (path.isEmpty() || path.length() > MAX_PATH_LENGTH) {
			throw new InvalidModuleException("module path must have 1 to " + MAX_PATH_LENGTH + " characters");
		}
		if (path.startsWith("/") || path.endsWith("/") || path.contains("//")) {
			throw new InvalidModuleException("malformed module path " + path + ": empty path element");
		}
		String[] elements = path.split("/");
		for (String element : elements) {
			for (int i = 0; i < element.length(); i++) {
				char c = element.charAt(i);
				if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || "-._~".indexOf(c) >= 0)) {
					throw new InvalidModuleException("malformed module path " + path + ": invalid char '" + c + "'");
				}
			}
			if (element.startsWith(".")) {
				throw new InvalidModuleException("malformed module path " + path + ": leading dot in path element");
			}
			checkElement(path, element);
		}
		String first = elements[0];
		if (!first.contains(".")) {
			throw new InvalidModuleException("malformed module path " + path + ": missing dot in first path element");
		}
		if (first.startsWith("-")) {
			throw new InvalidModuleException("malformed module path " + path + ": leading dash in first path element");
		}
		if (!first.chars().allMatch(c -> c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '.' || c == '-')) {
			throw new InvalidModuleException("malformed module path " + path + ": the first path element must be a lower case host name");
		}
		if (path.startsWith("gopkg.in/")) {
			if (!GOPKG_SUFFIX.matcher(path).matches()) {
				throw new InvalidModuleException("malformed module path " + path + ": invalid version suffix of a gopkg.in path");
			}
		} else if (elements.length > 1) {
			Matcher major = MAJOR_SUFFIX.matcher(elements[elements.length - 1]);
			if (major.matches() && (major.group(1).startsWith("0") || major.group(1).equals("1"))) {
				throw new InvalidModuleException("malformed module path " + path + ": invalid version suffix /" + elements[elements.length - 1]);
			}
		}
	}

	/**
	 * Checks that the major version of the version matches the module path: a path without major version suffix has {@code v0} or {@code v1} versions,
	 * a path ending in {@code /vN} or (for {@code gopkg.in}) {@code .vN} has {@code vN} versions.<br>
	 * {@code +incompatible} marks a version from {@code v2} on of a module without major version suffix and without {@code go.mod}, which predates modules.<br>
	 *
	 * @param hasGoMod Whether the module zip contains a {@code go.mod}
	 * @throws InvalidModuleException If the version does not fit the path
	 */
	public static void checkPathMajor(@NonNull String path, @NonNull String version, boolean hasGoMod) throws InvalidModuleException {
		Matcher matcher = VERSION.matcher(version);
		if (!matcher.matches()) {
			throw new InvalidModuleException("version " + version + " is not a canonical semantic version");
		}
		String versionMajor = matcher.group(1);
		boolean incompatible = isIncompatible(version);
		String pathMajor = null;
		Matcher gopkg = GOPKG_SUFFIX.matcher(path);
		if (path.startsWith("gopkg.in/") && gopkg.matches()) {
			pathMajor = gopkg.group(1);
		} else {
			Matcher suffix = MAJOR_SUFFIX.matcher(path.substring(path.lastIndexOf('/') + 1));
			if (path.contains("/") && suffix.matches()) {
				pathMajor = suffix.group(1);
			}
		}
		if (incompatible) {
			if (pathMajor != null) {
				throw new InvalidModuleException("version " + version + ": +incompatible is not allowed for a module path with a major version suffix");
			}
			if (versionMajor.equals("0") || versionMajor.equals("1")) {
				throw new InvalidModuleException("version " + version + ": +incompatible is not allowed, major version v" + versionMajor + " is compatible");
			}
			if (hasGoMod) {
				throw new InvalidModuleException("version " + version + ": +incompatible is not allowed, the module contains a go.mod file");
			}
			return;
		}
		if (pathMajor == null) {
			if (!versionMajor.equals("0") && !versionMajor.equals("1")) {
				throw new InvalidModuleException("version " + version + " requires the module path suffix /v" + versionMajor + " or +incompatible");
			}
		} else if (!pathMajor.equals(versionMajor)) {
			throw new InvalidModuleException("version " + version + " does not match the major version v" + pathMajor + " of the module path " + path);
		}
	}

	/**
	 * Returns the module path of the {@code module} directive of a {@code go.mod} file.<br>
	 *
	 * @return The path, null if the file has no module directive
	 */
	@Nullable
	public static String moduleDirective(@NonNull String goMod) {
		boolean block = false;
		for (String rawLine : goMod.split("\n")) {
			String line = rawLine;
			int comment = line.indexOf("//");
			if (comment >= 0) {
				line = line.substring(0, comment);
			}
			line = line.strip();
			if (line.isEmpty()) {
				continue;
			}
			if (block) {
				return line.equals(")") ? null : unquote(line);
			}
			if (!line.startsWith("module")) {
				continue;
			}
			String rest = line.substring("module".length());
			if (!rest.isEmpty() && !Character.isWhitespace(rest.charAt(0)) && rest.charAt(0) != '(' && rest.charAt(0) != '"' && rest.charAt(0) != '`') {
				continue;
			}
			rest = rest.strip();
			if (rest.equals("(")) {
				block = true;
				continue;
			}
			return rest.isEmpty() ? null : unquote(rest);
		}
		return null;
	}

	@NonNull
	private static String unquote(@NonNull String value) {
		if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"") || value.startsWith("`") && value.endsWith("`"))) {
			return value.substring(1, value.length() - 1);
		}
		return value;
	}

	/**
	 * The {@code go.mod} the go command synthesizes for a module without one, a module from before modules or a {@code +incompatible} version.<br>
	 */
	public static byte @NonNull [] synthesizedGoMod(@NonNull String module) {
		return ("module " + module + "\n").getBytes(StandardCharsets.UTF_8);
	}

	/**
	 * Checks a module zip like {@code zip.CheckZip} of {@code golang.org/x/mod/zip} and reads its {@code go.mod}.<br>
	 * <ul>
	 *     <li>Every entry starts with {@code {module}@{version}/}, the unescaped module path and version.</li>
	 *     <li>The paths below it are clean, consist of letters, digits and the punctuation the go command allows,
	 *     have no element that is {@code .}, {@code ..}, ends with a dot, is reserved on Windows or looks like a Windows short name,
	 *     and no two paths are equal without regard to case.</li>
	 *     <li>The zip, the sum of the uncompressed files and the {@code go.mod} and {@code LICENSE} files stay within the limits of the go command.</li>
	 * </ul>
	 * The files are not extracted, only the {@code go.mod} is read, so a zip that declares wrong sizes can not make the server decompress more than the {@code go.mod}.<br>
	 *
	 * @throws InvalidModuleException If the zip is not a valid module zip of the module version
	 */
	@NonNull
	public static ModuleZip readZip(@NonNull Path file, @NonNull String module, @NonNull String version) throws InvalidModuleException, IOException {
		if (Files.size(file) > MAX_ZIP_SIZE) {
			throw new InvalidModuleException("module zip is larger than " + (MAX_ZIP_SIZE >> 20) + " MiB");
		}
		String prefix = module + "@" + version + "/";
		byte[] goMod = null;
		long total = 0;
		int files = 0;
		Set<String> folded = new HashSet<>();
		try (ZipFile zip = new ZipFile(file.toFile(), StandardCharsets.UTF_8)) {
			Enumeration<? extends ZipEntry> entries = zip.entries();
			while (entries.hasMoreElements()) {
				ZipEntry entry = entries.nextElement();
				String name = entry.getName();
				if (!name.startsWith(prefix)) {
					throw new InvalidModuleException("file " + name + " does not have the prefix " + prefix);
				}
				String relative = name.substring(prefix.length());
				if (relative.isEmpty()) {
					continue;
				}
				boolean directory = relative.endsWith("/");
				if (directory) {
					relative = relative.substring(0, relative.length() - 1);
				}
				checkFilePath(relative);
				if (directory) {
					continue;
				}
				if (!folded.add(relative.toLowerCase(Locale.ROOT))) {
					throw new InvalidModuleException("file " + relative + " is contained twice (paths are compared without regard to case)");
				}
				long size = entry.getSize();
				if (size < 0) {
					throw new InvalidModuleException("file " + relative + " has no declared size");
				}
				total += size;
				files++;
				if (total > MAX_ZIP_SIZE) {
					throw new InvalidModuleException("the files of the module zip are larger than " + (MAX_ZIP_SIZE >> 20) + " MiB uncompressed");
				}
				if (relative.equals("go.mod")) {
					if (size > MAX_GO_MOD_SIZE) {
						throw new InvalidModuleException("go.mod is larger than " + (MAX_GO_MOD_SIZE >> 20) + " MiB");
					}
					try (InputStream input = zip.getInputStream(entry)) {
						goMod = input.readNBytes((int) MAX_GO_MOD_SIZE + 1);
					}
					if (goMod.length > MAX_GO_MOD_SIZE) {
						throw new InvalidModuleException("go.mod is larger than " + (MAX_GO_MOD_SIZE >> 20) + " MiB");
					}
				} else if (relative.equals("LICENSE") && size > MAX_LICENSE_SIZE) {
					throw new InvalidModuleException("LICENSE is larger than " + (MAX_LICENSE_SIZE >> 20) + " MiB");
				}
			}
		} catch (ZipException e) {
			throw new InvalidModuleException("not a valid zip file: " + e.getMessage());
		} catch (IllegalArgumentException e) {
			// The name of an entry is not valid UTF-8
			throw new InvalidModuleException("not a valid module zip: " + e.getMessage());
		}
		return new ModuleZip(goMod, total, files);
	}

	/**
	 * Checks the path of a file below the module root like {@code module.CheckFilePath}.<br>
	 */
	static void checkFilePath(@NonNull String path) throws InvalidModuleException {
		if (path.isEmpty() || path.startsWith("/") || path.endsWith("/") || path.contains("//")) {
			throw new InvalidModuleException("file path " + path + " is not clean");
		}
		for (String element : path.split("/")) {
			if (element.equals(".") || element.equals("..")) {
				throw new InvalidModuleException("file path " + path + " is not clean");
			}
			int i = 0;
			while (i < element.length()) {
				int c = element.codePointAt(i);
				boolean allowed = c < 0x80
					? c >= '0' && c <= '9' || c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || FILE_PUNCTUATION.indexOf(c) >= 0
					: Character.isLetter(c);
				if (!allowed) {
					throw new InvalidModuleException("file path " + path + ": invalid char " + new String(Character.toChars(c)));
				}
				i += Character.charCount(c);
			}
			checkElement(path, element);
		}
	}

	/**
	 * Checks the rules that apply to the elements of module paths and file paths alike.<br>
	 */
	private static void checkElement(@NonNull String path, @NonNull String element) throws InvalidModuleException {
		if (element.endsWith(".")) {
			throw new InvalidModuleException("malformed path " + path + ": trailing dot in path element");
		}
		int dot = element.indexOf('.');
		String shortName = dot < 0 ? element : element.substring(0, dot);
		if (WINDOWS_RESERVED.contains(shortName.toUpperCase(Locale.ROOT))) {
			throw new InvalidModuleException("malformed path " + path + ": " + shortName + " is a reserved file name on Windows");
		}
		int tilde = shortName.lastIndexOf('~');
		if (tilde >= 0 && tilde < shortName.length() - 1 && shortName.substring(tilde + 1).chars().allMatch(c -> c >= '0' && c <= '9')) {
			throw new InvalidModuleException("malformed path " + path + ": trailing tilde and digits in path element, which look like a Windows short name");
		}
	}

	/**
	 * The content of a checked module zip.<br>
	 *
	 * @param goMod The {@code go.mod} at the root of the module, null if the module has none
	 * @param size The uncompressed size of all files
	 * @param files The number of files
	 */
	public record ModuleZip(byte @Nullable [] goMod, long size, int files) {}

	/**
	 * A module path, version, zip or {@code go.mod} the go command would reject.<br>
	 */
	public static final class InvalidModuleException extends Exception {

		public InvalidModuleException(@NonNull String message) {
			super(message);
		}
	}
}
