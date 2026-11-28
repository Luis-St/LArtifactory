package net.luis.artifactory.handler.format;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;

/**
 * The core metadata of a Python distribution, the {@code METADATA} of a wheel or the {@code PKG-INFO} of a source distribution.<br>
 * <p>
 *     The format is a list of {@code Name: value} headers with indented continuation lines, followed by the long description as body.
 *     Older versions put the description into a {@code Description} header whose continuation lines start with eight spaces and a {@code |}.
 * </p>
 *
 * @param fields The values of each header, in the order of the file, names compared without regard to case
 * @param description The long description, null if there is none
 */
record PythonMetadata(@NonNull Map<String, List<String>> fields, @Nullable String description) {

	/**
	 * The maximum size of a metadata file, the long description is part of it.<br>
	 */
	static final int MAX_SIZE = 4 * 1024 * 1024;

	/**
	 * Parses a metadata file.<br>
	 */
	@NonNull
	static PythonMetadata parse(@NonNull String content) {
		Map<String, List<String>> fields = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
		String[] lines = content.replace("\r\n", "\n").split("\n", -1);
		int index = 0;
		String current = null;
		for (; index < lines.length; index++) {
			String line = lines[index];
			if (line.isEmpty()) {
				index++;
				break;
			}
			if ((line.startsWith(" ") || line.startsWith("\t")) && current != null) {
				List<String> values = fields.get(current);
				String continuation = line.strip();
				if (continuation.startsWith("|")) {
					continuation = continuation.substring(1);
				}
				values.set(values.size() - 1, values.getLast() + "\n" + continuation);
				continue;
			}
			int colon = line.indexOf(':');
			if (colon <= 0) {
				continue;
			}
			current = line.substring(0, colon).strip();
			fields.computeIfAbsent(current, _ -> new ArrayList<>()).add(line.substring(colon + 1).strip());
		}
		String body = index < lines.length ? String.join("\n", Arrays.copyOfRange(lines, index, lines.length)).strip() : "";
		String description = body.isEmpty() ? null : body;
		if (description == null && fields.containsKey("Description")) {
			String header = fields.get("Description").getFirst().strip();
			description = header.isEmpty() || "UNKNOWN".equals(header) ? null : header;
		}
		return new PythonMetadata(Collections.unmodifiableMap(fields), description);
	}

	/**
	 * Reads the metadata of a wheel, the {@code METADATA} of its {@code .dist-info} directory.<br>
	 *
	 * @return The metadata, null if the wheel has none
	 */
	@Nullable
	static PythonMetadata ofWheel(@NonNull Path file) throws IOException {
		Map<String, byte[]> entries = PackageArchive.zip(file, name -> PackageArchive.depth(name) == 1 && name.endsWith(".dist-info/METADATA"), MAX_SIZE);
		return entries.isEmpty() ? null : parse(new String(entries.values().iterator().next(), StandardCharsets.UTF_8));
	}

	/**
	 * Reads the metadata of a source distribution, the {@code PKG-INFO} of its top level directory, from a tar or a zip.<br>
	 *
	 * @return The metadata, null if the distribution has none
	 */
	@Nullable
	static PythonMetadata ofSdist(@NonNull Path file) throws IOException {
		Map<String, byte[]> entries = PackageArchive.isZip(file)
			? PackageArchive.zip(file, name -> PackageArchive.depth(name) == 1 && name.endsWith("/PKG-INFO"), MAX_SIZE)
			: PackageArchive.tar(file, name -> PackageArchive.depth(name) == 1 && name.endsWith("/PKG-INFO"), MAX_SIZE);
		return entries.isEmpty() ? null : parse(new String(entries.values().iterator().next(), StandardCharsets.UTF_8));
	}

	/**
	 * Reads the metadata of a wheel or a source distribution, chosen by the file name.<br>
	 *
	 * @return The metadata, null if the file has none
	 */
	@Nullable
	static PythonMetadata of(@NonNull Path file, @NonNull String fileName) throws IOException {
		return fileName.toLowerCase(Locale.ROOT).endsWith(".whl") ? ofWheel(file) : ofSdist(file);
	}

	/**
	 * The first value of a header, null if the header is missing or {@code UNKNOWN}, which old tools write for a missing value.<br>
	 */
	@Nullable
	String get(@NonNull String field) {
		List<String> values = this.fields.get(field);
		if (values == null || values.isEmpty()) {
			return null;
		}
		String value = values.getFirst().strip();
		return value.isEmpty() || "UNKNOWN".equals(value) ? null : value;
	}

	/**
	 * Whether the long description is Markdown, as its {@code Description-Content-Type} declares.<br>
	 */
	boolean isMarkdown() {
		String type = this.get("Description-Content-Type");
		return type != null && type.toLowerCase(Locale.ROOT).startsWith("text/markdown");
	}
}
