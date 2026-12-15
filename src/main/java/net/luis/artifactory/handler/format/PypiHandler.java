package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.ProxyService;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.repository.UpstreamPolicy;
import net.luis.artifactory.signing.*;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.Versions;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.luis.artifactory.http.Requests.*;

/**
 * PyPI repository implementing the simple repository API (PEP 503 / PEP 691) and the legacy upload API used by twine.<br>
 * <ul>
 *     <li>Index url for pip: {@code {base}/pypi/{repo}/simple/}</li>
 *     <li>Upload url for twine: {@code {base}/pypi/{repo}/}</li>
 * </ul>
 */
public class PypiHandler extends FormatHandler {
	
	private static final String JSON_TYPE = "application/vnd.pypi.simple.v1+json";
	private static final String LATEST_JSON_TYPE = "application/vnd.pypi.simple.latest+json";
	private static final String HTML_TYPE = "application/vnd.pypi.simple.v1+html";
	private static final String LATEST_HTML_TYPE = "application/vnd.pypi.simple.latest+html";
	/**
	 * The formats of the simple api in the order of the server preference, used when the client rates several equally.<br>
	 */
	private static final List<String> SIMPLE_TYPES = List.of(JSON_TYPE, LATEST_JSON_TYPE, HTML_TYPE, LATEST_HTML_TYPE, "text/html");
	private static final Pattern NORMALIZE = Pattern.compile("[-_.]+");
	private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+!-]*");
	private static final List<String> SDIST_EXTENSIONS = List.of(".tar.gz", ".tar.bz2", ".tar.xz", ".tgz", ".zip");
	private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.!+_-]{0,127}");
	private static final Pattern ANCHOR = Pattern.compile("<a\\s([^>]*)>(.*?)</a\\s*>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
	private static final Pattern ATTRIBUTE = Pattern.compile("([a-zA-Z_:][-a-zA-Z0-9_:.]*)\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)'|([^\\s\"'>]+))");
	private static final Pattern ENTITY = Pattern.compile("&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z]+);");
	private static final Pattern HASH = Pattern.compile("[0-9a-fA-F]{32,128}");
	/**
	 * The formats of the simple api requested from an upstream, json is preferred because it carries sizes and is parsed without guessing.<br>
	 */
	private static final String UPSTREAM_ACCEPT = JSON_TYPE + ", " + HTML_TYPE + ";q=0.2, text/html;q=0.1";
	private static final int MAX_PROJECT_PAGE_SIZE = 32 * 1024 * 1024;
	private static final int MAX_SIGNATURE_SIZE = 64 * 1024;
	private static final String SIGNATURE = ".asc";
	
	public PypiHandler(@NonNull Services services) {
		super(services);
	}
	
	@NonNull
	public static String normalize(@NonNull String name) {
		return NORMALIZE.matcher(name).replaceAll("-").toLowerCase(Locale.ROOT);
	}
	
	/**
	 * Checks that a distribution file belongs to the project and version.<br>
	 * <p>
	 *     Wheels and eggs are named {@code name-version-tags.ext} where neither name nor version contain a dash,
	 *     source distributions are named {@code name-version.ext} where legacy names may contain dashes but the version does not.
	 *     Names are compared normalized, versions ignoring case and the underscore escaping of wheels.
	 * </p>
	 */
	public static boolean matchesProject(@NonNull String fileName, @NonNull String name, @NonNull String version) {
		String lower = fileName.toLowerCase(Locale.ROOT);
		String fileProject;
		String fileVersion;
		if (lower.endsWith(".whl") || lower.endsWith(".egg")) {
			String[] parts = fileName.substring(0, fileName.length() - 4).split("-");
			if (parts.length < 3) {
				return false;
			}
			fileProject = parts[0];
			fileVersion = parts[1];
		} else {
			String extension = SDIST_EXTENSIONS.stream().filter(lower::endsWith).findFirst().orElse(null);
			if (extension == null) {
				return false;
			}
			String stem = fileName.substring(0, fileName.length() - extension.length());
			int dash = stem.lastIndexOf('-');
			if (dash <= 0) {
				return false;
			}
			fileProject = stem.substring(0, dash);
			fileVersion = stem.substring(dash + 1);
		}
		return normalize(fileProject).equals(normalize(name)) && sameVersion(fileVersion.replace('_', '-'), version.replace('_', '-'));
	}
	
	/**
	 * Compares versions as PEP 440 defines it ({@code 1.0.0-beta1} equals {@code 1.0.0b1}), including the local version label.<br>
	 * Versions that do not follow PEP 440 have to be equal ignoring case.<br>
	 */
	private static boolean sameVersion(@NonNull String first, @NonNull String second) {
		String a = Versions.normalizePep440(first);
		String b = Versions.normalizePep440(second);
		if (a == null || b == null) {
			return first.equalsIgnoreCase(second);
		}
		int plusA = a.indexOf('+');
		int plusB = b.indexOf('+');
		String localA = plusA < 0 ? "" : a.substring(plusA);
		String localB = plusB < 0 ? "" : b.substring(plusB);
		return Versions.PEP440.compare(a, b) == 0 && localA.equals(localB);
	}
	
	/**
	 * Selects the format of a simple api response, {@code format} overrides the {@code Accept} header.<br>
	 *
	 * @return The content type of the response
	 */
	@NonNull
	private static String responseType(@NonNull Context ctx) {
		ctx.header("Vary", "Accept");
		String format = ctx.queryParam("format");
		if (format != null) {
			return format.contains("json") ? JSON_TYPE : "text/html";
		}
		String accept = ctx.header("Accept");
		// Clients without Accept header predate PEP 691 and expect html
		String selected = accept == null || accept.isBlank() ? null : Requests.negotiate(ctx, SIMPLE_TYPES);
		if (selected == null) {
			return "text/html";
		}
		return switch (selected) {
			case JSON_TYPE, LATEST_JSON_TYPE -> JSON_TYPE;
			case HTML_TYPE, LATEST_HTML_TYPE -> HTML_TYPE;
			default -> "text/html";
		};
	}
	
	private static void html(@NonNull Context ctx, @NonNull String type, @NonNull String html) {
		Requests.html(ctx, 200, html);
		if (HTML_TYPE.equals(type)) {
			ctx.contentType(HTML_TYPE + "; charset=utf-8");
		}
	}
	
	@NonNull
	private static String fileName(@NonNull FileEntity file) {
		return file.path().substring(file.path().lastIndexOf('/') + 1);
	}
	
	@Override
	@NonNull
	public RepositoryType type() {
		return RepositoryType.PYPI;
	}
	
	@Override
	public void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		List<String> segments = Requests.decodedSegments(rawPath);
		boolean trailingSlash = rawPath.endsWith("/");
		String method = Requests.method(ctx);
		RepositoryClass kind = this.classOf(repository);
		
		if ("POST".equals(method) && (segments.isEmpty() || segments.equals(List.of("legacy")))) {
			if (kind != RepositoryClass.LOCAL) {
				this.authorizeAny(ctx, repository, AccessLevel.READ);
				throw readOnly();
			}
			this.upload(ctx, repository);
			return;
		}
		if (!"GET".equals(method) && !"HEAD".equals(method)) {
			throw HttpError.methodNotAllowed();
		}
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
		
		if (segments.isEmpty()) {
			ctx.redirect(this.repositoryUrl(ctx, repository) + "/simple/");
		} else if ("simple".equals(segments.getFirst()) && segments.size() == 1) {
			if (!trailingSlash) {
				ctx.redirect(this.repositoryUrl(ctx, repository) + "/simple/");
				return;
			}
			this.projectList(ctx, repository, kind, access);
		} else if ("simple".equals(segments.getFirst()) && segments.size() == 2) {
			String name = segments.get(1);
			String normalized = normalize(name);
			if (!trailingSlash || !normalized.equals(name)) {
				ctx.redirect(this.repositoryUrl(ctx, repository) + "/simple/" + normalized + "/", io.javalin.http.HttpStatus.MOVED_PERMANENTLY);
				return;
			}
			Principal principal = this.authorize(ctx, repository, AccessLevel.READ, normalized);
			if (kind == RepositoryClass.LOCAL) {
				this.projectPage(ctx, repository, normalized);
			} else {
				this.proxyProjectPage(ctx, repository, kind, principal, normalized);
			}
		} else if ("packages".equals(segments.getFirst()) && segments.size() == 2) {
			FileEntity file = this.services.artifacts().get(repository.name(), "packages/" + segments.get(1));
			if (file == null && segments.get(1).endsWith(SIGNATURE) && this.serveSignature(ctx, access, repository, segments.get(1))) {
				return;
			}
			if (file == null) {
				throw HttpError.notFound();
			}
			// Files of all projects share one directory, the project of the file decides
			access.requireFound(AccessLevel.READ, file.packageName(), HttpError::notFound);
			if (kind == RepositoryClass.LOCAL) {
				this.requireServable(repository, file);
			}
			this.services.artifacts().serve(ctx, file, "application/octet-stream");
		} else if ("packages".equals(segments.getFirst()) && segments.size() == 3) {
			// The links of remote and virtual repositories name the project, it selects the project page the file is resolved from
			String normalized = normalize(segments.get(1));
			Principal principal = this.authorize(ctx, repository, AccessLevel.READ, normalized);
			if (!this.serveFile(ctx, repository, kind, principal, normalized, segments.get(2))) {
				throw HttpError.notFound();
			}
		} else if ("pypi".equals(segments.getFirst()) && segments.size() == 3 && "json".equals(segments.get(2)) && kind == RepositoryClass.LOCAL) {
			this.authorize(ctx, repository, AccessLevel.READ, normalize(segments.get(1)));
			this.projectJson(ctx, repository, normalize(segments.get(1)));
		} else {
			throw HttpError.notFound();
		}
	}
	
	/**
	 * Lists the projects of the simple api, a caller restricted to some projects only finds those.<br>
	 * A remote repository lists the projects it cached, a virtual repository those of its members, the project list of an upstream such as pypi.org
	 * has hundreds of thousands of entries and pip never reads it.<br>
	 */
	private void projectList(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @NonNull RepositoryAccess access) throws Exception {
		SortedSet<String> names = new TreeSet<>();
		if (kind == RepositoryClass.VIRTUAL) {
			for (RepositoryAccess member : this.members(repository, access.principal())) {
				this.services.packages().packageNames(member.repository().name()).stream().filter(project -> member.allows(AccessLevel.READ, project)).forEach(names::add);
			}
		} else {
			names.addAll(this.services.packages().packageNames(repository.name()));
		}
		List<String> projects = names.stream().filter(project -> access.allows(AccessLevel.READ, project)).toList();
		String type = responseType(ctx);
		if (JSON_TYPE.equals(type)) {
			ObjectNode root = Json.object();
			root.putObject("meta").put("api-version", "1.1");
			ArrayNode array = root.putArray("projects");
			for (String project : projects) {
				array.addObject().put("name", project);
			}
			ctx.status(200).contentType(JSON_TYPE).result(Json.write(root));
			return;
		}
		
		StringBuilder html = new StringBuilder("<!DOCTYPE html>\n<html>\n  <head>\n    <meta name=\"pypi:repository-version\" content=\"1.1\">\n    <title>Simple index</title>\n  </head>\n  <body>\n");
		for (String project : projects) {
			html.append("    <a href=\"").append(escapeHtml(project)).append("/\">").append(escapeHtml(project)).append("</a>\n");
		}
		html.append("  </body>\n</html>\n");
		html(ctx, type, html.toString());
	}
	
	private void projectPage(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String normalized) throws Exception {
		List<DistributionFile> files = this.localFiles(repository, normalized, false);
		if (files.isEmpty()) {
			throw HttpError.notFound();
		}
		renderProjectPage(ctx, normalized, files);
	}
	
	/**
	 * Returns the distribution files of a project of a local repository.<br>
	 *
	 * @param projectLinks Whether the links name the project ({@code packages/{project}/{file}}), as the links of a virtual repository do
	 */
	@NonNull
	private List<DistributionFile> localFiles(@NonNull RepositoryEntity repository, @NonNull String normalized, boolean projectLinks) throws Exception {
		Map<String, PackageVersionEntity> versions = new HashMap<>();
		for (PackageVersionEntity version : this.services.packages().versions(repository.name(), normalized)) {
			versions.put(version.version(), version);
		}
		List<DistributionFile> files = new ArrayList<>();
		for (FileEntity file : this.servable(repository, this.services.artifacts().listByPackage(repository.name(), normalized))) {
			String fileName = fileName(file);
			String requiresPython = Json.text(Json.parseObject(file.metadata()), "requires_python");
			PackageVersionEntity version = file.version() == null ? null : versions.get(file.version());
			String url = "../../packages/" + (projectLinks ? normalized + "/" : "") + fileName;
			files.add(new DistributionFile(fileName, url, Map.of("sha256", file.sha256()), requiresPython == null || requiresPython.isBlank() ? null : requiresPython,
				version != null && version.yanked() ? "" : null, file.version(), file.size(), DateTimeFormatter.ISO_INSTANT.format(file.createdAt())));
		}
		return files;
	}
	
	/**
	 * Writes a project page of the simple api in the format the client asked for, html (PEP 503) or json (PEP 691).<br>
	 * The page declares the api version 1.1 if the size of every file is known, a page of an html upstream without sizes declares 1.0.<br>
	 */
	private static void renderProjectPage(@NonNull Context ctx, @NonNull String normalized, @NonNull List<DistributionFile> files) {
		boolean sized = files.stream().allMatch(file -> file.size() != null);
		String apiVersion = sized ? "1.1" : "1.0";
		String type = responseType(ctx);
		if (JSON_TYPE.equals(type)) {
			ObjectNode root = Json.object();
			root.putObject("meta").put("api-version", apiVersion);
			root.put("name", normalized);
			ArrayNode versionArray = root.putArray("versions");
			files.stream().map(DistributionFile::version).filter(Objects::nonNull).collect(java.util.stream.Collectors.toCollection(TreeSet::new)).forEach(versionArray::add);
			ArrayNode array = root.putArray("files");
			for (DistributionFile file : files) {
				ObjectNode entry = array.addObject();
				entry.put("filename", file.filename());
				entry.put("url", file.url());
				ObjectNode hashes = entry.putObject("hashes");
				file.hashes().forEach(hashes::put);
				if (file.requiresPython() != null) {
					entry.put("requires-python", file.requiresPython());
				}
				if (file.size() != null) {
					entry.put("size", file.size());
				}
				if (file.uploadTime() != null) {
					entry.put("upload-time", file.uploadTime());
				}
				if (file.yanked() == null) {
					entry.put("yanked", false);
				} else if (file.yanked().isEmpty()) {
					entry.put("yanked", true);
				} else {
					entry.put("yanked", file.yanked());
				}
			}
			ctx.status(200).contentType(JSON_TYPE).result(Json.write(root));
			return;
		}
		
		StringBuilder html = new StringBuilder("<!DOCTYPE html>\n<html>\n  <head>\n    <meta name=\"pypi:repository-version\" content=\"").append(apiVersion).append("\">\n    <title>Links for ")
			.append(escapeHtml(normalized)).append("</title>\n  </head>\n  <body>\n    <h1>Links for ").append(escapeHtml(normalized)).append("</h1>\n");
		for (DistributionFile file : files) {
			html.append("    <a href=\"").append(escapeHtml(file.url()));
			// pip verifies the download against the hash of the link, sha256 is preferred as the simple api recommends it
			String algorithm = file.hashes().containsKey("sha256") ? "sha256" : file.hashes().keySet().stream().sorted().findFirst().orElse(null);
			if (algorithm != null) {
				html.append("#").append(escapeHtml(algorithm)).append("=").append(escapeHtml(file.hashes().get(algorithm)));
			}
			html.append("\"");
			if (file.requiresPython() != null) {
				html.append(" data-requires-python=\"").append(escapeHtml(file.requiresPython())).append("\"");
			}
			if (file.yanked() != null) {
				html.append(" data-yanked=\"").append(escapeHtml(file.yanked())).append("\"");
			}
			html.append(">").append(escapeHtml(file.filename())).append("</a><br/>\n");
		}
		html.append("  </body>\n</html>\n");
		html(ctx, type, html.toString());
	}
	
	//region Remote and virtual repositories
	
	/**
	 * Returns the url of the simple index of an upstream: the upstream url itself, or {@code /simple} below it if the url has no path,
	 * because an index such as pypi.org serves its simple api there and users tend to enter the host only.<br>
	 */
	@NonNull
	static String indexUrl(@NonNull String url) {
		String path;
		try {
			path = URI.create(url).getPath();
		} catch (IllegalArgumentException e) {
			return url;
		}
		return path == null || path.isEmpty() || "/".equals(path) ? url.replaceAll("/+$", "") + "/simple" : url;
	}
	
	/**
	 * Returns the version of a distribution file from its name, in its PEP 440 normal form if it has one.<br>
	 *
	 * @return The version, null if the file name is no wheel, egg or source distribution name
	 */
	@Nullable
	static String fileVersion(@NonNull String fileName) {
		String lower = fileName.toLowerCase(Locale.ROOT);
		String version;
		if (lower.endsWith(".whl") || lower.endsWith(".egg")) {
			String[] parts = fileName.substring(0, fileName.length() - 4).split("-");
			if (parts.length < 2) {
				return null;
			}
			version = parts[1];
		} else {
			String extension = SDIST_EXTENSIONS.stream().filter(lower::endsWith).findFirst().orElse(null);
			if (extension == null) {
				return null;
			}
			String stem = fileName.substring(0, fileName.length() - extension.length());
			int dash = stem.lastIndexOf('-');
			if (dash <= 0 || dash == stem.length() - 1) {
				return null;
			}
			version = stem.substring(dash + 1);
		}
		String canonical = Versions.normalizePep440(version.replace('_', '-'));
		return canonical == null ? version : canonical;
	}
	
	/**
	 * Parses a project page of an upstream, a json page (PEP 691) or an html page (PEP 503).<br>
	 * The links are resolved against the url of the page, the hash of a link is taken from its fragment.<br>
	 *
	 * @return The files with their absolute upstream urls
	 */
	@NonNull
	static List<DistributionFile> parseProjectPage(@NonNull String content, @Nullable String contentType, @NonNull URI pageUri) {
		List<DistributionFile> files = new ArrayList<>();
		String trimmed = content.stripLeading();
		if ((contentType != null && contentType.toLowerCase(Locale.ROOT).contains("json")) || trimmed.startsWith("{")) {
			for (JsonNode file : Json.parseObject(content).path("files")) {
				String fileName = Json.text(file, "filename");
				String url = Json.text(file, "url");
				if (fileName == null || url == null || !FILE_NAME.matcher(fileName).matches()) {
					continue;
				}
				Map<String, String> hashes = new TreeMap<>();
				for (Map.Entry<String, JsonNode> hash : file.path("hashes").properties()) {
					if (hash.getValue().isString() && HASH.matcher(hash.getValue().asString()).matches()) {
						hashes.put(hash.getKey().toLowerCase(Locale.ROOT), hash.getValue().asString().toLowerCase(Locale.ROOT));
					}
				}
				JsonNode yankedNode = file.path("yanked");
				String yanked = yankedNode.isString() ? yankedNode.asString() : yankedNode.asBoolean(false) ? "" : null;
				Long size = file.path("size").isIntegralNumber() ? file.get("size").asLong() : null;
				String resolved = resolveLink(pageUri, url);
				if (resolved != null) {
					files.add(new DistributionFile(fileName, resolved, hashes, Json.text(file, "requires-python"), yanked, fileVersion(fileName), size, Json.text(file, "upload-time")));
				}
			}
			return files;
		}
		Matcher anchors = ANCHOR.matcher(content);
		while (anchors.find()) {
			Map<String, String> attributes = new HashMap<>();
			Matcher attribute = ATTRIBUTE.matcher(anchors.group(1));
			while (attribute.find()) {
				String value = attribute.group(2) != null ? attribute.group(2) : attribute.group(3) != null ? attribute.group(3) : Objects.requireNonNullElse(attribute.group(4), "");
				attributes.putIfAbsent(attribute.group(1).toLowerCase(Locale.ROOT), unescapeHtml(value));
			}
			String href = attributes.get("href");
			if (href == null) {
				continue;
			}
			Map<String, String> hashes = new TreeMap<>();
			int hash = href.indexOf('#');
			if (hash >= 0) {
				String fragment = href.substring(hash + 1);
				int equals = fragment.indexOf('=');
				if (equals > 0 && HASH.matcher(fragment.substring(equals + 1)).matches()) {
					hashes.put(fragment.substring(0, equals).toLowerCase(Locale.ROOT), fragment.substring(equals + 1).toLowerCase(Locale.ROOT));
				}
				href = href.substring(0, hash);
			}
			String fileName = unescapeHtml(anchors.group(2).replaceAll("<[^>]*>", "")).strip();
			if (!FILE_NAME.matcher(fileName).matches()) {
				String path = href.contains("?") ? href.substring(0, href.indexOf('?')) : href;
				fileName = Requests.decode(path.substring(path.lastIndexOf('/') + 1));
			}
			String resolved = resolveLink(pageUri, href);
			if (resolved != null && FILE_NAME.matcher(fileName).matches()) {
				String requiresPython = attributes.get("data-requires-python");
				files.add(new DistributionFile(fileName, resolved, hashes, requiresPython == null || requiresPython.isBlank() ? null : requiresPython, attributes.get("data-yanked"), fileVersion(fileName), null, null));
			}
		}
		return files;
	}
	
	@Nullable
	private static String resolveLink(@NonNull URI base, @NonNull String link) {
		try {
			URI resolved = base.resolve(link.strip());
			return UpstreamPolicy.isHttp(resolved) ? resolved.toString() : null;
		} catch (IllegalArgumentException e) {
			return null;
		}
	}
	
	@NonNull
	static String unescapeHtml(@NonNull String value) {
		if (value.indexOf('&') < 0) {
			return value;
		}
		Matcher matcher = ENTITY.matcher(value);
		StringBuilder builder = new StringBuilder();
		while (matcher.find()) {
			String entity = matcher.group(1);
			String replacement = switch (entity) {
				case "amp" -> "&";
				case "lt" -> "<";
				case "gt" -> ">";
				case "quot" -> "\"";
				case "apos" -> "'";
				default -> {
					try {
						int codePoint = entity.startsWith("#x") || entity.startsWith("#X") ? Integer.parseInt(entity.substring(2), 16) : entity.startsWith("#") ? Integer.parseInt(entity.substring(1)) : -1;
						yield Character.isValidCodePoint(codePoint) ? Character.toString(codePoint) : matcher.group();
					} catch (NumberFormatException e) {
						yield matcher.group();
					}
				}
			};
			matcher.appendReplacement(builder, Matcher.quoteReplacement(replacement));
		}
		matcher.appendTail(builder);
		return builder.toString();
	}
	
	/**
	 * Returns the files of a project of a remote repository as its upstream lists them, with their upstream urls.<br>
	 */
	@NonNull
	private List<DistributionFile> remoteFiles(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String normalized) throws Exception {
		URI uri = URI.create(indexUrl(remote.url()) + "/" + ProxyService.encodeSegment(normalized) + "/");
		RemoteContent.Document document = this.remoteContent.document(repository, remote, "simple/" + normalized, uri, Map.of("Accept", UPSTREAM_ACCEPT), MAX_PROJECT_PAGE_SIZE);
		return document == null ? List.of() : parseProjectPage(document.content(), document.contentType(), document.uri());
	}
	
	/**
	 * Serves a project page of a remote or virtual repository, the links point to this repository and keep the hashes of the upstream.<br>
	 * A virtual repository lists the files of all members that allow the caller to read the project, a file name found in several members is taken from the first.<br>
	 */
	private void proxyProjectPage(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String normalized) throws Exception {
		List<RepositoryAccess> sources = kind == RepositoryClass.REMOTE ? List.of(this.services.auth().access(principal, repository)) : this.members(repository, principal, normalized);
		Map<String, DistributionFile> files = new LinkedHashMap<>();
		for (RepositoryAccess source : sources) {
			RepositoryEntity member = source.repository();
			List<DistributionFile> memberFiles = this.classOf(member) == RepositoryClass.LOCAL ? this.localFiles(member, normalized, true) : this.remoteFiles(member, this.remoteConfig(member), normalized);
			for (DistributionFile file : memberFiles) {
				files.putIfAbsent(file.filename(), file.withUrl("../../packages/" + normalized + "/" + file.filename()));
			}
		}
		if (files.isEmpty()) {
			throw HttpError.notFound();
		}
		renderProjectPage(ctx, normalized, new ArrayList<>(files.values()));
	}
	
	/**
	 * Serves a file of a project: the stored file of a local repository, a file of a remote repository that its upstream lists for the project,
	 * or the file of the first member of a virtual repository that has it.<br>
	 *
	 * @return true if the request was served
	 */
	private boolean serveFile(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String normalized, @NonNull String fileName) throws Exception {
		if (!FILE_NAME.matcher(fileName).matches()) {
			return false;
		}
		switch (kind) {
			case LOCAL -> {
				FileEntity file = this.services.artifacts().get(repository.name(), "packages/" + fileName);
				if (file == null || !normalized.equals(file.packageName())) {
					return false;
				}
				this.requireServable(repository, file);
				this.services.artifacts().serve(ctx, file, "application/octet-stream");
				return true;
			}
			case REMOTE -> {
				return this.serveRemoteFile(ctx, repository, normalized, fileName);
			}
			case VIRTUAL -> {
				for (RepositoryAccess member : this.members(repository, principal, normalized)) {
					if (this.serveFile(ctx, member.repository(), this.classOf(member.repository()), principal, normalized, fileName)) {
						return true;
					}
				}
				return false;
			}
		}
		return false;
	}
	
	/**
	 * Serves a file of a remote repository. Only a file the upstream lists on the project page is fetched, from the url of its link,
	 * which may be another host (pypi.org links files.pythonhosted.org), and it has to match the hashes of the link.<br>
	 */
	private boolean serveRemoteFile(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String normalized, @NonNull String fileName) throws Exception {
		String path = "packages/" + fileName;
		FileEntity cached = this.services.artifacts().get(repository.name(), path);
		if (cached != null && normalized.equals(cached.packageName())) {
			this.services.artifacts().serve(ctx, cached, "application/octet-stream");
			return true;
		}
		RemoteConfigEntity remote = this.remoteConfig(repository);
		for (DistributionFile file : this.remoteFiles(repository, remote, normalized)) {
			if (!file.filename().equals(fileName)) {
				continue;
			}
			Map<String, String> digests = new HashMap<>();
			for (String algorithm : List.of("sha256", "sha512", "sha1", "md5")) {
				if (file.hashes().containsKey(algorithm)) {
					digests.put(algorithm, file.hashes().get(algorithm));
				}
			}
			ObjectNode fileMetadata = Json.object();
			if (file.requiresPython() != null) {
				fileMetadata.put("requires_python", file.requiresPython());
			}
			RemoteContent.CachedVersion version = file.version() == null ? null : new RemoteContent.CachedVersion(normalized, file.version(), Json.write(Json.object().put("name", normalized)), Json.write(fileMetadata));
			if (cached != null) {
				// The files of all projects share one directory, a file of the same name that another project links does not replace the cached file of the first,
				// it is passed through without caching, pip checks it against the hash of the link
				return this.remoteContent.stream(ctx, remote, path, URI.create(file.url()), "application/octet-stream");
			}
			return this.remoteContent.serveArtifact(ctx, repository, remote, path, URI.create(file.url()), version, digests);
		}
		return false;
	}
	
	/**
	 * A distribution file of a project page.<br>
	 *
	 * @param url The link of the file, an absolute upstream url or a link relative to the project page of this server
	 * @param hashes The hex digests of the file by algorithm
	 * @param yanked The reason the file was yanked, empty if it was yanked without reason, null if it is not yanked
	 * @param version The version of the file, null if it can not be read from the file name
	 * @param size The size of the file, null if the upstream did not declare it
	 */
	record DistributionFile(@NonNull String filename, @NonNull String url, @NonNull Map<String, String> hashes, @Nullable String requiresPython, @Nullable String yanked,
							@Nullable String version, @Nullable Long size, @Nullable String uploadTime) {
		
		@NonNull
		DistributionFile withUrl(@NonNull String link) {
			return new DistributionFile(this.filename, link, this.hashes, this.requiresPython, this.yanked, this.version, this.size, this.uploadTime);
		}
	}
	//endregion
	
	private void projectJson(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String normalized) throws Exception {
		List<PackageVersionEntity> versions = this.services.packages().versions(repository.name(), normalized);
		if (versions.isEmpty()) {
			throw HttpError.notFound();
		}
		List<FileEntity> files = this.servable(repository, this.services.artifacts().listByPackage(repository.name(), normalized));
		// The highest version, not the one uploaded last (e.g. a fix for an older release)
		PackageVersionEntity latest = versions.stream().max(Comparator.comparing(PackageVersionEntity::version, Versions.PEP440)).orElseThrow();
		ObjectNode latestMetadata = Json.parseObject(latest.metadata());
		
		ObjectNode root = Json.object();
		ObjectNode info = root.putObject("info");
		info.put("name", Json.text(latestMetadata, "name", normalized));
		info.put("version", latest.version());
		info.put("summary", Json.text(latestMetadata, "summary", ""));
		ObjectNode releases = root.putObject("releases");
		for (PackageVersionEntity version : versions) {
			ArrayNode array = releases.putArray(version.version());
			for (FileEntity file : files) {
				if (version.version().equals(file.version())) {
					ObjectNode entry = array.addObject();
					entry.put("filename", fileName(file));
					entry.put("url", this.repositoryUrl(ctx, repository) + "/" + file.path());
					entry.putObject("digests").put("sha256", file.sha256()).put("md5", file.md5());
					entry.put("size", file.size());
					entry.put("yanked", version.yanked());
					entry.put("upload_time_iso_8601", DateTimeFormatter.ISO_INSTANT.format(file.createdAt()));
				}
			}
		}
		json(ctx, 200, root);
	}
	
	/**
	 * Returns the version an upload belongs to: the normalized PEP 440 form, or an existing version that is equal to it,
	 * so {@code 1.0} and {@code 1.0.0} or {@code 1.0.0-beta1} and {@code 1.0.0b1} end up in one release.<br>
	 */
	@NonNull
	private String releaseVersion(@NonNull RepositoryEntity repository, @NonNull String normalized, @NonNull String version) throws Exception {
		String canonical = Versions.normalizePep440(version);
		if (canonical == null) {
			return version;
		}
		for (PackageVersionEntity existing : this.services.packages().versions(repository.name(), normalized)) {
			if (sameVersion(existing.version(), canonical)) {
				return existing.version();
			}
		}
		return canonical;
	}
	
	private void upload(@NonNull Context ctx, @NonNull RepositoryEntity repository) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.WRITE);
		if (!ctx.isMultipartFormData()) {
			throw HttpError.badRequest("Expected multipart/form-data upload");
		}
		
		String action = ctx.formParam(":action");
		if (action != null && !"file_upload".equals(action)) {
			throw HttpError.badRequest("Unsupported action: " + action);
		}
		Map<String, String> form = new HashMap<>();
		ctx.formParamMap().forEach((name, values) -> {
			if (!values.isEmpty()) {
				form.put(name, values.getFirst());
			}
		});
		UploadedFile content = ctx.uploadedFile("content");
		if (content == null) {
			throw HttpError.badRequest("Missing file content");
		}
		// Checked before the file is stored, the upload of a file that already exists is rejected without reading it
		this.checkUpload(access, form, content.filename());
		UploadedFile signatureFile = ctx.uploadedFile("gpg_signature");
		byte[] signature = null;
		if (signatureFile != null) {
			try (InputStream input = signatureFile.content()) {
				signature = input.readNBytes(MAX_SIGNATURE_SIZE + 1);
			}
			if (signature.length > MAX_SIGNATURE_SIZE) {
				throw HttpError.badRequest("The gpg_signature is larger than " + MAX_SIGNATURE_SIZE + " bytes");
			}
		}
		StoredBlob blob;
		try (InputStream input = content.content()) {
			blob = this.services.artifacts().upload(input);
		}
		this.publish(access, form, content.filename(), blob, signature);
		text(ctx, 200, "OK");
	}
	
	/**
	 * Serves the signature that was uploaded with a file ({@code gpg_signature}) at the url of the file with {@code .asc}, as PyPI served it.<br>
	 *
	 * @return true if the file has a signature
	 */
	private boolean serveSignature(@NonNull Context ctx, @NonNull RepositoryAccess access, @NonNull RepositoryEntity repository, @NonNull String fileName) throws Exception {
		FileEntity file = this.services.artifacts().get(repository.name(), "packages/" + fileName.substring(0, fileName.length() - SIGNATURE.length()));
		byte[] signature = file == null ? null : signature(file);
		if (signature == null) {
			return false;
		}
		access.requireFound(AccessLevel.READ, file.packageName(), HttpError::notFound);
		ctx.status(200).contentType("text/plain").header("Content-Length", String.valueOf(signature.length));
		if (!Requests.isHead(ctx)) {
			ctx.result(signature);
		}
		return true;
	}
	
	/**
	 * The signature that was uploaded with a file, it is kept base64 encoded in the metadata of the file, it is small and belongs to the file.<br>
	 *
	 * @return The signature, null if the file was uploaded without one
	 */
	static byte @Nullable [] signature(@NonNull FileEntity file) {
		if (file.metadata() == null) {
			return null;
		}
		String encoded = Json.text(Json.parseObject(file.metadata()), "gpg_signature");
		try {
			return encoded == null ? null : Base64.getDecoder().decode(encoded);
		} catch (IllegalArgumentException e) {
			return null;
		}
	}
	
	@Nullable
	private static String formValue(@NonNull Map<String, String> form, @NonNull String field) {
		String value = form.get(field);
		return value == null || value.isBlank() ? null : value.strip();
	}
	
	@NonNull
	private static String required(@NonNull Map<String, String> form, @NonNull String field) {
		String value = formValue(form, field);
		if (value == null) {
			throw HttpError.badRequest("Missing field: " + field);
		}
		return value;
	}
	
	private static void putIfPresent(@NonNull Map<String, String> form, @NonNull ObjectNode node, @NonNull String field) {
		String value = formValue(form, field);
		if (value != null) {
			node.put(field, value);
		}
	}
	
	/**
	 * Checks the fields of an upload and the file name against the project, and that the file does not exist unless the repository allows redeploys.<br>
	 *
	 * @return The path of the file
	 */
	@NonNull
	private String checkUpload(@NonNull RepositoryAccess access, @NonNull Map<String, String> form, @NonNull String fileName) throws Exception {
		RepositoryEntity repository = access.repository();
		String name = required(form, "name");
		String declaredVersion = required(form, "version");
		if (!VERSION.matcher(declaredVersion).matches()) {
			throw HttpError.badRequest("Invalid version: " + declaredVersion);
		}
		if (fileName.contains("/") || fileName.contains("\\") || !FILE_NAME.matcher(fileName).matches()) {
			throw HttpError.badRequest("Invalid file name: " + fileName);
		}
		String normalized = normalize(name);
		if (!access.allows(AccessLevel.WRITE, normalized)) {
			throw access.forbidden(AccessLevel.WRITE, normalized);
		}
		// Files of all projects share one directory, so a file must belong to the uploaded project and version,
		// otherwise an upload could claim (or with redeploys overwrite) the file name of another project
		if (!matchesProject(fileName, name, declaredVersion)) {
			throw HttpError.badRequest("File name " + fileName + " does not match project " + name + " " + declaredVersion);
		}
		String path = "packages/" + fileName;
		FileEntity existing = this.services.artifacts().get(repository.name(), path);
		if (existing != null && !repository.allowRedeploy()) {
			throw HttpError.conflict("File already exists: " + fileName);
		}
		return path;
	}
	
	/**
	 * Records an uploaded distribution file with the metadata of the upload form, the fields of the legacy upload api that twine sends.<br>
	 * The blob is released if the upload is rejected.<br>
	 *
	 * @return The path of the file
	 */
	@NonNull
	private String publish(@NonNull RepositoryAccess access, @NonNull Map<String, String> form, @NonNull String fileName, @NonNull StoredBlob blob, byte @Nullable [] signature) throws Exception {
		RepositoryEntity repository = access.repository();
		Principal principal = access.principal();
		try {
			String path = this.checkUpload(access, form, fileName);
			String name = required(form, "name");
			String normalized = normalize(name);
			String version = this.releaseVersion(repository, normalized, required(form, "version"));
			String sha256 = formValue(form, "sha256_digest");
			String md5 = formValue(form, "md5_digest");
			if ((sha256 != null && !sha256.equalsIgnoreCase(blob.sha256())) || (md5 != null && !md5.equalsIgnoreCase(blob.md5()))) {
				throw HttpError.badRequest("sha256_digest does not match uploaded content");
			}
			
			ObjectNode fileMetadata = Json.object();
			putIfPresent(form, fileMetadata, "requires_python");
			putIfPresent(form, fileMetadata, "filetype");
			putIfPresent(form, fileMetadata, "pyversion");
			putIfPresent(form, fileMetadata, "metadata_version");
			this.requireSignature(repository, fileName, blob, signature);
			if (signature != null) {
				fileMetadata.put("gpg_signature", Base64.getEncoder().encodeToString(signature));
			}
			ObjectNode versionMetadata = Json.object();
			versionMetadata.put("name", name);
			putIfPresent(form, versionMetadata, "summary");
			putIfPresent(form, versionMetadata, "author");
			putIfPresent(form, versionMetadata, "license");
			putIfPresent(form, versionMetadata, "home_page");
			
			this.services.artifacts().transaction(work -> {
				// Checked again inside the transaction, the file may have been uploaded since the check above
				if (!repository.allowRedeploy() && this.services.artifacts().get(work, repository.name(), path) != null) {
					throw HttpError.conflict("File already exists: " + fileName);
				}
				this.services.artifacts().put(work, repository.name(), path, blob, "application/octet-stream", normalized, version, Json.write(fileMetadata), username(principal));
				this.services.packages().upsert(work, repository.name(), normalized, version, Json.write(versionMetadata), username(principal));
				return null;
			});
			return path;
		} catch (HttpError | SqlException e) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			if (SqlErrors.isUniqueViolation(e)) {
				throw HttpError.conflict("File already exists: " + fileName);
			}
			throw e;
		}
	}
	
	/**
	 * Requires a valid signature of a trusted key if the repository requires signatures.<br>
	 * twine sends the signature with the file in one request, so an unsigned or invalid upload is rejected before anything is stored.<br>
	 *
	 * @throws HttpError 400 if the repository requires signatures and the file has no valid one
	 */
	private void requireSignature(@NonNull RepositoryEntity repository, @NonNull String fileName, @NonNull StoredBlob blob, byte @Nullable [] signature) throws SqlException {
		if (this.services.signatures().policy(repository.name()) != SignatureService.Policy.REQUIRE) {
			return;
		}
		if (signature == null) {
			throw HttpError.badRequest(fileName + " has no signature (gpg_signature, twine upload --sign), the repository requires a valid signature of a trusted key");
		}
		SignatureCheck.Signature result = this.services.signatures().verifyDetached(repository.name(), blob.sha256(), signature);
		if (result.statusValue() != SignatureStatus.VALID) {
			throw HttpError.badRequest(fileName + (result.statusValue() == SignatureStatus.UNKNOWN_KEY ? " is signed by a key the repository does not trust" + (result.keyFingerprint() == null ? "" : " (" + result.keyFingerprint() + ")")
				: " has an invalid signature" + (result.detail() == null ? "" : ": " + result.detail())) + ", the repository requires a valid signature of a trusted key");
		}
	}
	
	/**
	 * Refuses a stored file without a valid signature of a trusted key if the repository requires signatures.<br>
	 * An upload is checked before it is stored, but a file that was stored before the policy was set to require, or whose key was removed since, is not.<br>
	 *
	 * @throws HttpError 403 if the repository requires signatures and the file has no valid one
	 */
	private void requireServable(@NonNull RepositoryEntity repository, @NonNull FileEntity file) throws SqlException {
		if (this.services.signatures().policy(repository.name()) != SignatureService.Policy.REQUIRE) {
			return;
		}
		SignatureCheck check = this.services.signatures().checkDetached(file, signature(file), null);
		if (!check.valid()) {
			throw HttpError.forbidden(fileName(file) + (check.statusValue() == SignatureStatus.UNSIGNED ? " has no signature" : check.statusValue() == SignatureStatus.UNKNOWN_KEY ? " is signed by a key the repository does not trust"
				: " has an invalid signature") + ", the repository requires a valid signature of a trusted key");
		}
	}
	
	/**
	 * The files that are served, all files unless the repository requires signatures, then those with a valid signature, so pip does not pick a file it can not download.<br>
	 */
	@NonNull
	private List<FileEntity> servable(@NonNull RepositoryEntity repository, @NonNull List<FileEntity> files) throws SqlException {
		if (files.isEmpty() || this.services.signatures().policy(repository.name()) != SignatureService.Policy.REQUIRE) {
			return files;
		}
		List<SignatureService.Detached> detached = new ArrayList<>();
		for (FileEntity file : files) {
			byte[] signature = signature(file);
			detached.add(new SignatureService.Detached(file, signature == null ? null : TrustedKey.sha256Hex(signature), () -> signature, null));
		}
		Map<String, SignatureCheck> checks = this.services.signatures().checkAll(repository.name(), "packages/", detached);
		return files.stream().filter(file -> checks.get(file.path()) != null && checks.get(file.path()).valid()).toList();
	}
	
	/**
	 * Requires a valid signature of every promoted file if the target requires signatures, the signature is promoted with the metadata of the file.<br>
	 */
	@Override
	protected void validatePromoted(@NonNull Promotion promotion, @NonNull PromotedVersion plan) throws Exception {
		RepositoryEntity target = promotion.target().repository();
		for (PromotedFile file : plan.files()) {
			byte[] signature = file.source() == null ? null : signature(file.source());
			this.requireSignature(target, file.path().substring(file.path().lastIndexOf('/') + 1), file.blob(), signature);
		}
	}
	
	/**
	 * The signature status of the files of a version: the result of the signature that was uploaded with each file, if the repository verifies signatures.<br>
	 */
	@Override
	@NonNull
	public List<FileSignature> signatures(@NonNull RepositoryAccess access, @NonNull String packageName, @NonNull String version) throws Exception {
		RepositoryEntity repository = access.repository();
		if (this.classOf(repository) != RepositoryClass.LOCAL || this.services.signatures().policy(repository.name()) == SignatureService.Policy.OFF || !access.allowsVersion(AccessLevel.READ, packageName, version)) {
			return List.of();
		}
		List<FileSignature> result = new ArrayList<>();
		for (FileEntity file : this.services.artifacts().listByVersion(repository.name(), packageName, version)) {
			result.add(new FileSignature(file.path(), this.services.signatures().checkDetached(file, signature(file), null), false));
		}
		result.sort(Comparator.comparing(FileSignature::path));
		return result;
	}
	
	@Override
	@NonNull
	public SignatureSummary verifySignatures(@NonNull RepositoryEntity repository) throws Exception {
		if (this.classOf(repository) != RepositoryClass.LOCAL || this.services.signatures().policy(repository.name()) == SignatureService.Policy.OFF) {
			return new SignatureSummary(0, 0);
		}
		List<SignatureService.Detached> files = new ArrayList<>();
		for (FileEntity file : this.services.artifacts().list(repository.name(), "packages/")) {
			byte[] signature = signature(file);
			files.add(new SignatureService.Detached(file, signature == null ? null : TrustedKey.sha256Hex(signature), () -> signature, null));
		}
		Map<String, SignatureCheck> checks = this.services.signatures().checkAll(repository.name(), "packages/", files);
		return new SignatureSummary(checks.size(), (int) checks.values().stream().filter(SignatureCheck::valid).count());
	}
	
	/**
	 * Publishes a wheel or a source distribution of the web ui, the fields twine sends are read from the core metadata of the file.<br>
	 * An identical file that is already stored is not an error, so a repeated upload of the web ui succeeds.<br>
	 */
	@Override
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		Upload.Part file = upload.requireFile("file");
		String fileName = file.fileName();
		String lower = fileName.toLowerCase(Locale.ROOT);
		if (!lower.endsWith(".whl") && SDIST_EXTENSIONS.stream().noneMatch(lower::endsWith)) {
			throw HttpError.badRequest(fileName + " is neither a wheel nor a source distribution (.tar.gz, .zip)");
		}
		PythonMetadata metadata;
		try {
			metadata = this.services.artifacts().blobStore().withLocalFile(file.blob().sha256(), path -> PythonMetadata.of(path, fileName));
		} catch (IOException e) {
			throw HttpError.badRequest(fileName + " is not a readable distribution: " + e.getMessage());
		}
		if (metadata == null || metadata.get("Name") == null || metadata.get("Version") == null) {
			throw HttpError.badRequest(fileName + " contains no core metadata with Name and Version (METADATA or PKG-INFO)");
		}
		Map<String, String> form = new HashMap<>();
		form.put("name", Objects.requireNonNull(metadata.get("Name")));
		form.put("version", Objects.requireNonNull(metadata.get("Version")));
		putIfPresent(form, "summary", metadata.get("Summary"));
		putIfPresent(form, "author", Objects.requireNonNullElse(metadata.get("Author"), Objects.requireNonNullElse(metadata.get("Author-email"), "")));
		putIfPresent(form, "license", Objects.requireNonNullElse(metadata.get("License-Expression"), Objects.requireNonNullElse(metadata.get("License"), "")).lines().findFirst().orElse(""));
		putIfPresent(form, "home_page", metadata.get("Home-page"));
		putIfPresent(form, "requires_python", metadata.get("Requires-Python"));
		putIfPresent(form, "metadata_version", metadata.get("Metadata-Version"));
		boolean wheel = lower.endsWith(".whl");
		form.put("filetype", wheel ? "bdist_wheel" : "sdist");
		String[] parts = fileName.substring(0, fileName.length() - (wheel ? 4 : 0)).split("-");
		form.put("pyversion", wheel && parts.length >= 5 ? parts[parts.length - 3] : "source");
		
		String path = "packages/" + fileName;
		FileEntity existing = this.services.artifacts().get(upload.repository().name(), path);
		if (existing != null && existing.sha256().equals(file.blob().sha256())) {
			return new Upload.Result(normalize(form.get("name")), this.releaseVersion(upload.repository(), normalize(form.get("name")), form.get("version")), List.of(path), false);
		}
		Upload.Part signature = upload.file("signature");
		if (signature != null && signature.blob().size() > MAX_SIGNATURE_SIZE) {
			throw HttpError.badRequest("The signature is larger than " + MAX_SIGNATURE_SIZE + " bytes");
		}
		this.publish(upload.access(), form, fileName, file.blob(), signature == null ? null : this.services.artifacts().blobStore().read(signature.blob().sha256()));
		String normalized = normalize(form.get("name"));
		return new Upload.Result(normalized, this.releaseVersion(upload.repository(), normalized, form.get("version")), List.of(path), true);
	}
	
	private static void putIfPresent(@NonNull Map<String, String> form, @NonNull String field, @Nullable String value) {
		if (value != null && !value.isBlank()) {
			form.put(field, value.strip());
		}
	}
}
