package net.luis.artifactory.handler.format;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.tukaani.xz.XZInputStream;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Reads the indexes of an apt repository: the files a {@code Release} lists with their hashes, and the paragraphs of a {@code Packages} file.<br>
 */
final class DebianIndex {

	private static final int XZ_MEMORY_LIMIT_KIB = 256 * 1024;
	private static final Pattern HEX = Pattern.compile("[0-9a-f]+");

	private DebianIndex() {}

	/**
	 * Parses a {@code Release} file, the hash lines below {@code SHA256:} and {@code SHA512:} have the form {@code  {hex} {size} {path}}.<br>
	 */
	@NonNull
	static Release parseRelease(@NonNull String text) {
		Map<String, String> fields = new HashMap<>();
		Map<String, long[]> sizes = new LinkedHashMap<>();
		Map<String, String> sha256 = new HashMap<>();
		Map<String, String> sha512 = new HashMap<>();
		String section = null;
		for (String line : text.replace("\r\n", "\n").split("\n")) {
			if (line.startsWith(" ") || line.startsWith("\t")) {
				if (!"SHA256".equalsIgnoreCase(section) && !"SHA512".equalsIgnoreCase(section)) {
					continue;
				}
				String[] parts = line.strip().split("\\s+");
				if (parts.length != 3 || !HEX.matcher(parts[0].toLowerCase(Locale.ROOT)).matches()) {
					continue;
				}
				long size;
				try {
					size = Long.parseLong(parts[1]);
				} catch (NumberFormatException e) {
					continue;
				}
				sizes.put(parts[2], new long[] { size });
				("SHA256".equalsIgnoreCase(section) ? sha256 : sha512).put(parts[2], parts[0].toLowerCase(Locale.ROOT));
				continue;
			}
			int colon = line.indexOf(':');
			if (colon <= 0) {
				section = null;
				continue;
			}
			section = line.substring(0, colon).strip();
			fields.put(section.toLowerCase(Locale.ROOT), line.substring(colon + 1).strip());
		}
		Map<String, Entry> entries = new LinkedHashMap<>();
		for (Map.Entry<String, long[]> file : sizes.entrySet()) {
			entries.put(file.getKey(), new Entry(file.getKey(), file.getValue()[0], sha256.get(file.getKey()), sha512.get(file.getKey())));
		}
		return new Release(Collections.unmodifiableMap(entries), "yes".equalsIgnoreCase(fields.get("acquire-by-hash")), words(fields.get("components")), words(fields.get("architectures")));
	}

	@NonNull
	private static List<String> words(@Nullable String value) {
		return value == null || value.isBlank() ? List.of() : List.of(value.strip().split("\\s+"));
	}

	/**
	 * Decompresses an index by the extension of its name, {@code .gz} and {@code .xz} are supported, a name without one of them is not compressed.<br>
	 *
	 * @throws IOException If the compression is not supported
	 */
	@NonNull
	static InputStream decompress(@NonNull String name, @NonNull InputStream input) throws IOException {
		if (name.endsWith(".gz")) {
			return new GZIPInputStream(input, 64 * 1024);
		}
		if (name.endsWith(".xz")) {
			return new XZInputStream(new BufferedInputStream(input, 64 * 1024), XZ_MEMORY_LIMIT_KIB);
		}
		if (name.endsWith(".bz2") || name.endsWith(".lzma") || name.endsWith(".zst")) {
			throw new IOException("Unsupported index compression: " + name);
		}
		return input;
	}

	/**
	 * Calls the consumer for every paragraph of a {@code Packages} file, each paragraph ends with a line break and has no empty line.<br>
	 */
	static void paragraphs(@NonNull InputStream input, @NonNull Consumer<String> consumer) throws IOException {
		BufferedReader reader = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8), 64 * 1024);
		StringBuilder paragraph = new StringBuilder();
		String line;
		while ((line = reader.readLine()) != null) {
			if (line.isBlank()) {
				if (!paragraph.isEmpty()) {
					consumer.accept(paragraph.toString());
					paragraph.setLength(0);
				}
				continue;
			}
			paragraph.append(line).append('\n');
		}
		if (!paragraph.isEmpty()) {
			consumer.accept(paragraph.toString());
		}
	}

	/**
	 * Returns the value of a single line field of a paragraph, null if the paragraph has no such field.<br>
	 */
	@Nullable
	static String field(@NonNull String paragraph, @NonNull String name) {
		int start = 0;
		while (start < paragraph.length()) {
			int end = paragraph.indexOf('\n', start);
			end = end < 0 ? paragraph.length() : end;
			if (paragraph.regionMatches(true, start, name, 0, name.length()) && paragraph.length() > start + name.length() && paragraph.charAt(start + name.length()) == ':') {
				return paragraph.substring(start + name.length() + 1, end).strip();
			}
			start = end + 1;
		}
		return null;
	}

	/**
	 * A file listed in a {@code Release}.<br>
	 *
	 * @param path The path below {@code dists/{distribution}/}
	 * @param sha256 The SHA-256 of the file in lower case, null if the {@code Release} lists none
	 * @param sha512 The SHA-512 of the file in lower case, null if the {@code Release} lists none
	 */
	record Entry(@NonNull String path, long size, @Nullable String sha256, @Nullable String sha512) {

		/**
		 * The directory of the file below {@code dists/{distribution}/}, empty for a file at the top.<br>
		 */
		@NonNull
		String directory() {
			int slash = this.path.lastIndexOf('/');
			return slash < 0 ? "" : this.path.substring(0, slash);
		}
	}

	/**
	 * The parsed {@code Release} of a distribution.<br>
	 *
	 * @param entries The listed files by path
	 * @param acquireByHash Whether the indexes are also available below {@code by-hash/}
	 */
	record Release(@NonNull Map<String, Entry> entries, boolean acquireByHash, @NonNull List<String> components, @NonNull List<String> architectures) {

		/**
		 * Returns the file of a directory with the hash, as requested below {@code {directory}/by-hash/{algorithm}/{hex}}.<br>
		 */
		@Nullable
		Entry byHash(@NonNull String directory, @NonNull String algorithm, @NonNull String hex) {
			for (Entry entry : this.entries.values()) {
				if (!entry.directory().equals(directory)) {
					continue;
				}
				String hash = "SHA256".equals(algorithm) ? entry.sha256() : "SHA512".equals(algorithm) ? entry.sha512() : null;
				if (hex.equals(hash)) {
					return entry;
				}
			}
			return null;
		}

		/**
		 * Returns the {@code Packages} file of a component and an architecture, the smallest of the listed compressions this server can read.<br>
		 */
		@Nullable
		Entry packages(@NonNull String component, @NonNull String architecture) {
			String base = component + "/binary-" + architecture + "/Packages";
			for (String suffix : List.of(".xz", ".gz", "")) {
				Entry entry = this.entries.get(base + suffix);
				if (entry != null && entry.sha256() != null) {
					return entry;
				}
			}
			return null;
		}
	}
}
