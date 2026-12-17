package net.luis.artifactory.handler.format;

import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.PackageVersionEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.DocumentService.Document;
import net.luis.artifactory.repository.DocumentService.Documents;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.storage.LocalBlobs;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.Toml;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Extracts the README and the LICENSE of a package version from its files, each format keeps them in another place.<br>
 * <p>
 *     Every document is read up to {@link #MAX_SIZE} bytes, a longer one is cut off and marked as truncated, and a file that is not text is ignored.
 *     Markdown files ({@code .md}, {@code .markdown}) are returned as {@code markdown}, every other file as {@code text},
 *     also reStructuredText, which the web ui shows as it is instead of rendering it.
 * </p>
 */
public final class PackageDocuments {

	private static final Logger LOGGER = LoggerFactory.getLogger(PackageDocuments.class);
	/**
	 * The maximum size of a document in bytes, a README beyond it is cut off.<br>
	 */
	public static final int MAX_SIZE = 256 * 1024;
	/**
	 * The maximum number of bytes read of a compressed document of a Debian package before it is decompressed.<br>
	 */
	private static final int MAX_COMPRESSED_SIZE = 1024 * 1024;
	public static final String MARKDOWN = "markdown";
	public static final String TEXT = "text";
	private static final Pattern MARKDOWN_HEADING = Pattern.compile("^#{1,6} +\\S", Pattern.MULTILINE);
	private static final List<String> TEXT_EXTENSIONS = List.of("", "md", "markdown", "txt", "rst", "adoc", "asciidoc", "org", "text");

	private PackageDocuments() {}

	@NonNull
	private static String extension(@NonNull String fileName) {
		int dot = fileName.lastIndexOf('.');
		return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
	}

	@NonNull
	private static String stem(@NonNull String fileName) {
		int dot = fileName.indexOf('.');
		return (dot < 0 ? fileName : fileName.substring(0, dot)).toLowerCase(Locale.ROOT);
	}

	/**
	 * The rank of a file name as README, lower is better, -1 if it is no README.<br>
	 */
	static int readmeRank(@NonNull String fileName) {
		String lower = fileName.toLowerCase(Locale.ROOT);
		if (!"readme".equals(stem(lower))) {
			return -1;
		}
		return switch (lower) {
			case "readme.md" -> 0;
			case "readme.markdown" -> 1;
			case "readme" -> 2;
			case "readme.txt" -> 3;
			case "readme.rst" -> 4;
			default -> TEXT_EXTENSIONS.contains(extension(lower)) ? 5 : 6;
		};
	}

	/**
	 * The rank of a file name as LICENSE, lower is better, -1 if it is no LICENSE.<br>
	 * {@code LICENSE-MIT} and {@code LICENSE-APACHE} of dual licensed crates count as well.<br>
	 */
	static int licenseRank(@NonNull String fileName) {
		String lower = fileName.toLowerCase(Locale.ROOT);
		if (!TEXT_EXTENSIONS.contains(extension(lower))) {
			return -1;
		}
		String stem = stem(lower);
		return switch (stem) {
			case "license" -> "license.md".equals(lower) ? 0 : "license.txt".equals(lower) ? 1 : 2;
			case "licence" -> 3;
			case "copying" -> 4;
			case "copyright" -> 6;
			default -> stem.startsWith("license-") || stem.startsWith("license_") || stem.startsWith("licence-") ? 5 : -1;
		};
	}

	/**
	 * Builds a document of the content of a file, null if the content is not text.<br>
	 *
	 * @param content The content, longer than {@link #MAX_SIZE} if it was cut off
	 */
	@Nullable
	static Document document(@NonNull String name, byte @NonNull [] content, @Nullable String format) {
		boolean truncated = content.length > MAX_SIZE;
		byte[] data = truncated ? Arrays.copyOf(content, MAX_SIZE) : content;
		String text;
		try {
			text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(data)).toString();
		} catch (CharacterCodingException e) {
			if (!truncated) {
				// Not UTF-8, a legacy text file is shown with replaced characters, a binary file not at all
				text = new String(data, StandardCharsets.ISO_8859_1);
			} else {
				// The cut may split a character, the end is decoded leniently
				text = new String(data, StandardCharsets.UTF_8);
			}
		}
		if (text.indexOf('\0') >= 0 || text.isBlank()) {
			return null;
		}
		String resolved = format != null ? format : switch (extension(name)) {
			case "md", "markdown" -> MARKDOWN;
			default -> TEXT;
		};
		return new Document(fileName(name), resolved, text, truncated);
	}

	@NonNull
	private static String fileName(@NonNull String name) {
		return name.substring(name.lastIndexOf('/') + 1);
	}

	/**
	 * Picks the best ranked entry of the archive entries.<br>
	 */
	@Nullable
	private static Document best(@NonNull Map<String, byte[]> entries, @NonNull Function<String, Integer> rank) {
		String best = null;
		int bestRank = Integer.MAX_VALUE;
		for (String name : entries.keySet()) {
			int value = rank.apply(fileName(name));
			if (value >= 0 && value < bestRank) {
				best = name;
				bestRank = value;
			}
		}
		return best == null ? null : document(best, entries.get(best), null);
	}

	private static boolean isCandidate(@NonNull String name) {
		String file = fileName(name);
		return readmeRank(file) >= 0 || licenseRank(file) >= 0;
	}

	/**
	 * Extracts the documents of a version.<br>
	 *
	 * @param version The version, its metadata may hold the README (npm)
	 * @param files The files of the version
	 * @param blobs Resolves the digest of a file to the stored content
	 */
	@NonNull
	public static Documents extract(@NonNull RepositoryType type, @Nullable PackageVersionEntity version, @NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) {
		try {
			return switch (type) {
				case MAVEN -> maven(files, blobs);
				case NPM -> npm(version, files, blobs);
				case PYPI -> pypi(files, blobs);
				case NUGET -> nuget(files, blobs);
				case CARGO -> cargo(files, blobs);
				case GO -> go(files, blobs);
				case DEBIAN -> debian(files, blobs);
				case GENERIC -> folder(files, blobs);
				case OCI -> Documents.NONE;
			};
		} catch (HttpError e) {
			// An unreachable storage location must not be stored as a version without documents
			throw e;
		} catch (Exception e) {
			// A broken archive has no documents, it should not fail the page of the version
			LOGGER.debug("Could not read the documents of {} {}: {}", version == null ? "" : version.packageName(), version == null ? "" : version.version(), e.getMessage());
			return Documents.NONE;
		}
	}

	/**
	 * Picks the README and the LICENSE of the files directly in a folder of a generic repository.<br>
	 */
	@NonNull
	public static Documents folder(@NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) throws IOException {
		FileEntity readme = bestFile(files, PackageDocuments::readmeRank);
		FileEntity license = bestFile(files, PackageDocuments::licenseRank);
		return new Documents(readme == null ? null : read(readme, blobs), license == null ? null : read(license, blobs));
	}

	@Nullable
	private static FileEntity bestFile(@NonNull List<FileEntity> files, @NonNull Function<String, Integer> rank) {
		FileEntity best = null;
		int bestRank = Integer.MAX_VALUE;
		for (FileEntity file : files) {
			int value = rank.apply(fileName(file.path()));
			if (value >= 0 && value < bestRank && file.size() <= MAX_SIZE * 4L) {
				best = file;
				bestRank = value;
			}
		}
		return best;
	}

	@Nullable
	private static Document read(@NonNull FileEntity file, @NonNull LocalBlobs blobs) throws IOException {
		try (InputStream input = blobs.open(file.sha256())) {
			return document(file.path(), input.readNBytes(MAX_SIZE + 1), null);
		}
	}

	/**
	 * Takes the first document found, the files are searched in the given order.<br>
	 */
	@NonNull
	private static Documents first(@NonNull List<Documents> found) {
		Document readme = null;
		Document license = null;
		for (Documents documents : found) {
			readme = readme == null ? documents.readme() : readme;
			license = license == null ? documents.license() : license;
		}
		return new Documents(readme, license);
	}

	/**
	 * The README and LICENSE of a jar at its root or in {@code META-INF}, the sources jar is searched first, it more often contains them.<br>
	 */
	@NonNull
	private static Documents maven(@NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) throws IOException {
		List<FileEntity> jars = files.stream()
			.filter(file -> file.path().endsWith(".jar") && !file.path().endsWith("-javadoc.jar"))
			.sorted(Comparator.comparing((FileEntity file) -> !file.path().endsWith("-sources.jar")).thenComparing(FileEntity::path))
			.toList();
		List<Documents> found = new ArrayList<>();
		for (FileEntity jar : jars) {
			Map<String, byte[]> entries = blobs.withLocalFile(jar.sha256(), path -> PackageArchive.zip(path, name -> (PackageArchive.depth(name) == 0 || (name.startsWith("META-INF/") && PackageArchive.depth(name) == 1)) && isCandidate(name), MAX_SIZE));
			// An entry at the root is preferred over one in META-INF
			Map<String, byte[]> root = new LinkedHashMap<>();
			Map<String, byte[]> meta = new LinkedHashMap<>();
			entries.forEach((name, content) -> (name.startsWith("META-INF/") ? meta : root).put(name, content));
			found.add(new Documents(best(root, PackageDocuments::readmeRank), best(root, PackageDocuments::licenseRank)));
			found.add(new Documents(best(meta, PackageDocuments::readmeRank), best(meta, PackageDocuments::licenseRank)));
		}
		return first(found);
	}

	/**
	 * The README of the metadata the client published (the {@code readme} field) or the README of the tarball, and the LICENSE of the tarball.<br>
	 */
	@NonNull
	private static Documents npm(@Nullable PackageVersionEntity version, @NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) throws IOException {
		Document published = null;
		if (version != null) {
			ObjectNode metadata = Json.parseObject(version.metadata());
			String readme = Json.text(metadata, "readme");
			// npm writes this placeholder for a package without README
			if (readme != null && !readme.isBlank() && !readme.startsWith("ERROR: No README data found")) {
				String name = Json.text(metadata, "readmeFilename", "README.md");
				published = document(name, readme.getBytes(StandardCharsets.UTF_8), null);
			}
		}
		List<Documents> found = new ArrayList<>();
		found.add(new Documents(published, null));
		for (FileEntity file : files) {
			if (file.path().endsWith(".tgz")) {
				Map<String, byte[]> entries = blobs.withLocalFile(file.sha256(), path -> PackageArchive.tar(path, name -> PackageArchive.depth(name) == 1 && isCandidate(name), MAX_SIZE));
				found.add(new Documents(best(entries, PackageDocuments::readmeRank), best(entries, PackageDocuments::licenseRank)));
			}
		}
		return first(found);
	}

	/**
	 * The long description of the core metadata as README and the license files of the distribution, wheels are searched before source distributions.<br>
	 */
	@NonNull
	private static Documents pypi(@NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) throws IOException {
		List<FileEntity> ordered = files.stream().sorted(Comparator.comparing((FileEntity file) -> !file.path().endsWith(".whl")).thenComparing(FileEntity::path)).toList();
		List<Documents> found = new ArrayList<>();
		for (FileEntity file : ordered) {
			found.add(blobs.withLocalFile(file.sha256(), path -> pypi(file, path)));
		}
		return first(found);
	}
	
	@NonNull
	private static Documents pypi(@NonNull FileEntity file, @NonNull Path path) throws IOException {
		String fileName = fileName(file.path());
		PythonMetadata metadata = PythonMetadata.of(path, fileName);
		Document readme = null;
		Document license = null;
		if (metadata != null && metadata.description() != null) {
			String type = Objects.requireNonNullElse(metadata.get("Description-Content-Type"), "").toLowerCase(Locale.ROOT);
			String name = metadata.isMarkdown() ? "README.md" : type.startsWith("text/x-rst") ? "README.rst" : "README";
			readme = document(name, metadata.description().getBytes(StandardCharsets.UTF_8), metadata.isMarkdown() ? MARKDOWN : TEXT);
		}
		if (fileName.endsWith(".whl")) {
			// PEP 639 puts the license files below .dist-info/licenses, older backends into .dist-info
			Map<String, byte[]> entries = PackageArchive.zip(path, name -> name.contains(".dist-info/") && (PackageArchive.depth(name) == 1 || name.contains(".dist-info/licenses/")) && licenseRank(fileName(name)) >= 0, MAX_SIZE);
			license = best(entries, PackageDocuments::licenseRank);
		} else {
			Map<String, byte[]> entries = PackageArchive.isZip(path)
				? PackageArchive.zip(path, name -> PackageArchive.depth(name) == 1 && isCandidate(name), MAX_SIZE)
				: PackageArchive.tar(path, name -> PackageArchive.depth(name) == 1 && isCandidate(name), MAX_SIZE);
			readme = readme != null ? readme : best(entries, PackageDocuments::readmeRank);
			license = best(entries, PackageDocuments::licenseRank);
		}
		if (license == null && metadata != null) {
			// Without a license file the declared license, an expression such as MIT or for old packages the whole text
			String declared = Objects.requireNonNullElse(metadata.get("License-Expression"), Objects.requireNonNullElse(metadata.get("License"), ""));
			license = declared.isBlank() ? null : document("License", declared.getBytes(StandardCharsets.UTF_8), TEXT);
		}
		return new Documents(readme, license);
	}

	/**
	 * The README and the license file the nuspec names, otherwise a README and LICENSE at the root of the package or the license expression.<br>
	 */
	@NonNull
	private static Documents nuget(@NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) throws Exception {
		for (FileEntity file : files) {
			if (!file.path().endsWith(".nupkg")) {
				continue;
			}
			return blobs.withLocalFile(file.sha256(), PackageDocuments::nuget);
		}
		return Documents.NONE;
	}
	
	@NonNull
	private static Documents nuget(@NonNull Path path) throws Exception {
		Map<String, byte[]> nuspecs = PackageArchive.zip(path, name -> PackageArchive.depth(name) == 0 && name.toLowerCase(Locale.ROOT).endsWith(".nuspec"), 1024 * 1024);
		String readmePath = null;
		String licensePath = null;
		String expression = null;
		if (!nuspecs.isEmpty()) {
			Element metadata = nuspecMetadata(nuspecs.values().iterator().next());
			if (metadata != null) {
				readmePath = childText(metadata, "readme");
				Element license = child(metadata, "license");
				if (license != null && "file".equals(license.getAttribute("type"))) {
					licensePath = license.getTextContent().strip();
				} else if (license != null && "expression".equals(license.getAttribute("type"))) {
					expression = license.getTextContent().strip();
				}
			}
		}
		String wantedReadme = readmePath == null ? null : readmePath.replace('\\', '/');
		String wantedLicense = licensePath == null ? null : licensePath.replace('\\', '/');
		Map<String, byte[]> entries = PackageArchive.zip(path, name -> name.equals(wantedReadme) || name.equals(wantedLicense) || (PackageArchive.depth(name) == 0 && isCandidate(name)), MAX_SIZE);
		Document readme = wantedReadme != null && entries.containsKey(wantedReadme) ? document(wantedReadme, entries.get(wantedReadme), null)
			: best(rootEntries(entries), PackageDocuments::readmeRank);
		Document license = wantedLicense != null && entries.containsKey(wantedLicense) ? document(wantedLicense, entries.get(wantedLicense), null)
			: best(rootEntries(entries), PackageDocuments::licenseRank);
		if (license == null && expression != null && !expression.isEmpty()) {
			license = document("License", expression.getBytes(StandardCharsets.UTF_8), TEXT);
		}
		return new Documents(readme, license);
	}

	@NonNull
	private static Map<String, byte[]> rootEntries(@NonNull Map<String, byte[]> entries) {
		Map<String, byte[]> root = new LinkedHashMap<>();
		entries.forEach((name, content) -> {
			if (PackageArchive.depth(name) == 0) {
				root.put(name, content);
			}
		});
		return root;
	}

	@Nullable
	private static Element nuspecMetadata(byte @NonNull [] data) throws Exception {
		DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
		factory.setNamespaceAware(true);
		factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
		factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
		org.w3c.dom.Document document = factory.newDocumentBuilder().parse(new ByteArrayInputStream(data));
		return child(document.getDocumentElement(), "metadata");
	}

	@Nullable
	private static Element child(@Nullable Element parent, @NonNull String name) {
		if (parent == null) {
			return null;
		}
		for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
			if (node instanceof Element element && name.equals(element.getLocalName() != null ? element.getLocalName() : element.getTagName())) {
				return element;
			}
		}
		return null;
	}

	@Nullable
	private static String childText(@NonNull Element parent, @NonNull String name) {
		Element child = child(parent, name);
		if (child == null) {
			return null;
		}
		String text = child.getTextContent().strip();
		return text.isEmpty() ? null : text;
	}

	/**
	 * The README and the license file the {@code Cargo.toml} of the crate names, otherwise a README and LICENSE at the root of the crate.<br>
	 */
	@NonNull
	private static Documents cargo(@NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) throws IOException {
		for (FileEntity file : files) {
			if (!file.path().endsWith(".crate")) {
				continue;
			}
			Map<String, byte[]> entries = blobs.withLocalFile(file.sha256(), path -> PackageArchive.tar(path, name -> PackageArchive.depth(name) == 1 || isCandidate(name), MAX_SIZE));
			String root = entries.keySet().stream().findFirst().map(name -> name.substring(0, name.indexOf('/') + 1)).orElse("");
			String readmePath = null;
			String licensePath = null;
			byte[] manifest = entries.get(root + "Cargo.toml");
			if (manifest != null && manifest.length <= MAX_SIZE) {
				try {
					JsonNode pkg = Toml.parse(new String(manifest, StandardCharsets.UTF_8)).path("package");
					readmePath = pkg.path("readme").isString() ? pkg.get("readme").asString() : null;
					licensePath = pkg.path("license-file").isString() ? pkg.get("license-file").asString() : null;
				} catch (IllegalArgumentException e) {
					LOGGER.debug("Could not parse the Cargo.toml of {}: {}", file.path(), e.getMessage());
				}
			}
			Map<String, byte[]> top = new LinkedHashMap<>();
			entries.forEach((name, content) -> {
				if (PackageArchive.depth(name) == 1 && isCandidate(name)) {
					top.put(name, content);
				}
			});
			Document readme = named(entries, root, readmePath);
			Document license = named(entries, root, licensePath);
			return new Documents(readme != null ? readme : best(top, PackageDocuments::readmeRank), license != null ? license : best(top, PackageDocuments::licenseRank));
		}
		return Documents.NONE;
	}

	@Nullable
	private static Document named(@NonNull Map<String, byte[]> entries, @NonNull String root, @Nullable String path) {
		if (path == null || path.isBlank()) {
			return null;
		}
		String normalized = root + path.replace('\\', '/').replaceFirst("^\\./", "");
		byte[] content = entries.get(normalized);
		return content == null ? null : document(normalized, content, null);
	}

	/**
	 * The README and LICENSE at the root of the module, the directory {@code {module}@{version}/} of the zip.<br>
	 */
	@NonNull
	private static Documents go(@NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) throws IOException {
		for (FileEntity file : files) {
			if (!file.path().endsWith(".zip") || file.packageName() == null || file.version() == null) {
				continue;
			}
			String prefix = file.packageName() + "@" + file.version() + "/";
			Map<String, byte[]> entries = blobs.withLocalFile(file.sha256(), path -> PackageArchive.zip(path, name -> name.startsWith(prefix) && name.indexOf('/', prefix.length()) < 0 && isCandidate(name), MAX_SIZE));
			return new Documents(best(entries, PackageDocuments::readmeRank), best(entries, PackageDocuments::licenseRank));
		}
		return Documents.NONE;
	}

	/**
	 * The {@code copyright} of the package below {@code usr/share/doc} as LICENSE and a README there, compressed or not.<br>
	 */
	@NonNull
	private static Documents debian(@NonNull List<FileEntity> files, @NonNull LocalBlobs blobs) throws IOException {
		for (FileEntity file : files) {
			if (!file.path().endsWith(".deb") || file.packageName() == null) {
				continue;
			}
			String prefix = "usr/share/doc/" + file.packageName() + "/";
			Map<String, byte[]> entries;
			try (InputStream input = blobs.open(file.sha256())) {
				entries = DebianPackage.readDataFiles(input, name -> name.startsWith(prefix) && name.indexOf('/', prefix.length()) < 0
					&& ("copyright".equals(fileName(name)) || readmeRank(fileName(name).replaceFirst("\\.gz$", "")) >= 0), MAX_COMPRESSED_SIZE, PackageArchive.MAX_TAR_SCAN);
			}
			Map<String, byte[]> plain = new LinkedHashMap<>();
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				if (entry.getKey().endsWith(".gz")) {
					try (InputStream input = new GZIPInputStream(new ByteArrayInputStream(entry.getValue()))) {
						plain.put(entry.getKey().substring(0, entry.getKey().length() - 3), input.readNBytes(MAX_SIZE + 1));
					} catch (IOException e) {
						// A compressed document that was cut off is skipped
					}
				} else {
					plain.put(entry.getKey(), entry.getValue().length > MAX_SIZE ? Arrays.copyOf(entry.getValue(), MAX_SIZE + 1) : entry.getValue());
				}
			}
			byte[] copyright = plain.get(prefix + "copyright");
			return new Documents(best(plain, PackageDocuments::readmeRank), copyright == null ? null : copyright(prefix + "copyright", copyright));
		}
		return Documents.NONE;
	}
	
	/**
	 * The {@code copyright} of a Debian package, as markdown if it is written in markdown, otherwise as text.<br>
	 * <p>
	 *     The file has no extension, so its format can only be told from its content.
	 *     A machine-readable copyright (DEP-5) starts with a {@code Format:} field and stays text, its indented paragraphs would break as markdown.
	 *     Any other copyright with a markdown heading is rendered as markdown, a free form copyright uses no headings of this form,
	 *     while packages built from a project often copy its {@code LICENSE.md}.
	 * </p>
	 */
	@Nullable
	static Document copyright(@NonNull String name, byte @NonNull [] content) {
		Document document = document(name, content, TEXT);
		if (document == null || !isMarkdownCopyright(document.content())) {
			return document;
		}
		return new Document(document.name(), MARKDOWN, document.content(), document.truncated());
	}
	
	static boolean isMarkdownCopyright(@NonNull String content) {
		String text = content.stripLeading();
		if (text.regionMatches(true, 0, "Format:", 0, "Format:".length())) {
			return false;
		}
		return MARKDOWN_HEADING.matcher(text).find();
	}
}
