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
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.Versions;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.time.format.DateTimeFormatter;
import java.util.*;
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
	
	@NonNull
	private static String required(@NonNull Context ctx, @NonNull String field) {
		String value = ctx.formParam(field);
		if (value == null || value.isBlank()) {
			throw HttpError.badRequest("Missing field: " + field);
		}
		return value.strip();
	}
	
	private static void putIfPresent(@NonNull Context ctx, @NonNull ObjectNode node, @NonNull String field) {
		String value = ctx.formParam(field);
		if (value != null && !value.isBlank()) {
			node.put(field, value.strip());
		}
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
		
		if ("POST".equals(method) && (segments.isEmpty() || segments.equals(List.of("legacy")))) {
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
			this.projectList(ctx, repository, access);
		} else if ("simple".equals(segments.getFirst()) && segments.size() == 2) {
			String name = segments.get(1);
			String normalized = normalize(name);
			if (!trailingSlash || !normalized.equals(name)) {
				ctx.redirect(this.repositoryUrl(ctx, repository) + "/simple/" + normalized + "/", io.javalin.http.HttpStatus.MOVED_PERMANENTLY);
				return;
			}
			this.authorize(ctx, repository, AccessLevel.READ, normalized);
			this.projectPage(ctx, repository, normalized);
		} else if ("packages".equals(segments.getFirst()) && segments.size() == 2) {
			FileEntity file = this.services.artifacts().get(repository.name(), "packages/" + segments.get(1));
			if (file == null) {
				throw HttpError.notFound();
			}
			// Files of all projects share one directory, the project of the file decides
			access.requireFound(AccessLevel.READ, file.packageName(), HttpError::notFound);
			this.services.artifacts().serve(ctx, file, "application/octet-stream");
		} else if ("pypi".equals(segments.getFirst()) && segments.size() == 3 && "json".equals(segments.get(2))) {
			this.authorize(ctx, repository, AccessLevel.READ, normalize(segments.get(1)));
			this.projectJson(ctx, repository, normalize(segments.get(1)));
		} else {
			throw HttpError.notFound();
		}
	}
	
	/**
	 * Lists the projects of the simple api, a caller restricted to some projects only finds those.<br>
	 */
	private void projectList(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryAccess access) throws Exception {
		List<String> projects = this.services.packages().packageNames(repository.name()).stream().filter(project -> access.allows(AccessLevel.READ, project)).toList();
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
		List<FileEntity> files = this.services.artifacts().listByPackage(repository.name(), normalized);
		if (files.isEmpty()) {
			throw HttpError.notFound();
		}
		Map<String, PackageVersionEntity> versions = new HashMap<>();
		for (PackageVersionEntity version : this.services.packages().versions(repository.name(), normalized)) {
			versions.put(version.version(), version);
		}
		
		String type = responseType(ctx);
		if (JSON_TYPE.equals(type)) {
			ObjectNode root = Json.object();
			root.putObject("meta").put("api-version", "1.1");
			root.put("name", normalized);
			ArrayNode versionArray = root.putArray("versions");
			new TreeSet<>(versions.keySet()).forEach(versionArray::add);
			ArrayNode array = root.putArray("files");
			for (FileEntity file : files) {
				ObjectNode metadata = Json.parseObject(file.metadata());
				ObjectNode entry = array.addObject();
				String fileName = fileName(file);
				entry.put("filename", fileName);
				entry.put("url", "../../packages/" + fileName);
				entry.putObject("hashes").put("sha256", file.sha256());
				String requiresPython = Json.text(metadata, "requires_python");
				if (requiresPython != null && !requiresPython.isBlank()) {
					entry.put("requires-python", requiresPython);
				}
				entry.put("size", file.size());
				entry.put("upload-time", DateTimeFormatter.ISO_INSTANT.format(file.createdAt()));
				PackageVersionEntity version = file.version() == null ? null : versions.get(file.version());
				entry.put("yanked", version != null && version.yanked());
			}
			ctx.status(200).contentType(JSON_TYPE).result(Json.write(root));
			return;
		}
		
		StringBuilder html = new StringBuilder("<!DOCTYPE html>\n<html>\n  <head>\n    <meta name=\"pypi:repository-version\" content=\"1.1\">\n    <title>Links for ")
			.append(escapeHtml(normalized)).append("</title>\n  </head>\n  <body>\n    <h1>Links for ").append(escapeHtml(normalized)).append("</h1>\n");
		for (FileEntity file : files) {
			ObjectNode metadata = Json.parseObject(file.metadata());
			String fileName = fileName(file);
			html.append("    <a href=\"../../packages/").append(escapeHtml(fileName)).append("#sha256=").append(file.sha256()).append("\"");
			String requiresPython = Json.text(metadata, "requires_python");
			if (requiresPython != null && !requiresPython.isBlank()) {
				html.append(" data-requires-python=\"").append(escapeHtml(requiresPython)).append("\"");
			}
			PackageVersionEntity version = file.version() == null ? null : versions.get(file.version());
			if (version != null && version.yanked()) {
				html.append(" data-yanked=\"\"");
			}
			html.append(">").append(escapeHtml(fileName)).append("</a><br/>\n");
		}
		html.append("  </body>\n</html>\n");
		html(ctx, type, html.toString());
	}
	
	private void projectJson(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String normalized) throws Exception {
		List<PackageVersionEntity> versions = this.services.packages().versions(repository.name(), normalized);
		if (versions.isEmpty()) {
			throw HttpError.notFound();
		}
		List<FileEntity> files = this.services.artifacts().listByPackage(repository.name(), normalized);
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
		Principal principal = access.principal();
		if (!ctx.isMultipartFormData()) {
			throw HttpError.badRequest("Expected multipart/form-data upload");
		}
		
		String action = ctx.formParam(":action");
		if (action != null && !"file_upload".equals(action)) {
			throw HttpError.badRequest("Unsupported action: " + action);
		}
		String name = required(ctx, "name");
		String declaredVersion = required(ctx, "version");
		if (!VERSION.matcher(declaredVersion).matches()) {
			throw HttpError.badRequest("Invalid version: " + declaredVersion);
		}
		UploadedFile content = ctx.uploadedFile("content");
		if (content == null) {
			throw HttpError.badRequest("Missing file content");
		}
		String fileName = content.filename();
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
		String version = this.releaseVersion(repository, normalized, declaredVersion);
		String path = "packages/" + fileName;
		FileEntity existing = this.services.artifacts().get(repository.name(), path);
		if (existing != null && !repository.allowRedeploy()) {
			throw HttpError.conflict("File already exists: " + fileName);
		}
		
		StoredBlob blob;
		try (InputStream input = content.content()) {
			blob = this.services.artifacts().upload(input);
		}
		String sha256 = ctx.formParam("sha256_digest");
		String md5 = ctx.formParam("md5_digest");
		if ((sha256 != null && !sha256.isBlank() && !sha256.strip().equalsIgnoreCase(blob.sha256())) || (md5 != null && !md5.isBlank() && !md5.strip().equalsIgnoreCase(blob.md5()))) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			throw HttpError.badRequest("sha256_digest does not match uploaded content");
		}
		
		ObjectNode fileMetadata = Json.object();
		putIfPresent(ctx, fileMetadata, "requires_python");
		putIfPresent(ctx, fileMetadata, "filetype");
		putIfPresent(ctx, fileMetadata, "pyversion");
		putIfPresent(ctx, fileMetadata, "metadata_version");
		ObjectNode versionMetadata = Json.object();
		versionMetadata.put("name", name);
		putIfPresent(ctx, versionMetadata, "summary");
		putIfPresent(ctx, versionMetadata, "author");
		putIfPresent(ctx, versionMetadata, "license");
		putIfPresent(ctx, versionMetadata, "home_page");
		
		try {
			this.services.artifacts().transaction(work -> {
				// Checked again inside the transaction, the file may have been uploaded since the check above
				if (!repository.allowRedeploy() && this.services.artifacts().get(work, repository.name(), path) != null) {
					throw HttpError.conflict("File already exists: " + fileName);
				}
				this.services.artifacts().put(work, repository.name(), path, blob, "application/octet-stream", normalized, version, Json.write(fileMetadata), username(principal));
				this.services.packages().upsert(work, repository.name(), normalized, version, Json.write(versionMetadata), username(principal));
				return null;
			});
		} catch (SqlException e) {
			if (SqlErrors.isUniqueViolation(e)) {
				throw HttpError.conflict("File already exists: " + fileName);
			}
			throw e;
		}
		text(ctx, 200, "OK");
	}
}
