package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.AuditService;
import net.luis.artifactory.repository.ProxyService;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.Versions;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;

/**
 * npm registry implementing the CouchDB style registry API used by npm, yarn and pnpm.<br>
 * Registry url: {@code {base}/npm/{repo}/}<br>
 */
public class NpmHandler extends FormatHandler {
	
	private static final Pattern NAME = Pattern.compile("(@[a-z0-9][a-z0-9._~-]*/)?[a-z0-9._~][a-z0-9._~-]*");
	private static final Pattern TAG = Pattern.compile("[A-Za-z][A-Za-z0-9._-]*");
	/**
	 * A strict semantic version, a version such as {@code latest} or {@code 1.0} would shadow a dist tag or become an invalid tarball name.<br>
	 */
	private static final Pattern SEMVER = Pattern.compile(
		"(0|[1-9]\\d*)\\.(0|[1-9]\\d*)\\.(0|[1-9]\\d*)" +
			"(?:-(?:0|[1-9]\\d*|\\d*[a-zA-Z-][0-9a-zA-Z-]*)(?:\\.(?:0|[1-9]\\d*|\\d*[a-zA-Z-][0-9a-zA-Z-]*))*)?" +
			"(?:\\+[0-9a-zA-Z-]+(?:\\.[0-9a-zA-Z-]+)*)?"
	);
	/**
	 * The fields of the latest version a packument carries at its root.<br>
	 */
	private static final List<String> DESCRIPTIVE_FIELDS = List.of("description", "readme", "license", "homepage", "repository", "keywords", "author", "bugs", "maintainers");
	private static final int MAX_SEARCH_SIZE = 250;
	static final String ABBREVIATED_TYPE = "application/vnd.npm.install-v1+json";
	/**
	 * The fields of a version in the abbreviated packument, as the public registry serves it.<br>
	 */
	private static final List<String> ABBREVIATED_FIELDS = List.of("name", "version", "deprecated", "dependencies", "optionalDependencies", "devDependencies", "bundleDependencies",
		"bundledDependencies", "peerDependencies", "peerDependenciesMeta", "acceptDependencies", "bin", "directories", "dist", "engines", "_hasShrinkwrap", "hasInstallScript", "cpu", "os", "libc", "funding", "license");
	private static final Pattern TARBALL_FILE = Pattern.compile("[A-Za-z0-9._~+-]+\\.tgz");
	/**
	 * The maximum size of the {@code package.json} and the README of a tarball uploaded with the web ui.<br>
	 */
	private static final int MAX_PACKAGE_JSON_SIZE = 1024 * 1024;
	private static final int MAX_PACKUMENT_SIZE = 64 * 1024 * 1024;
	private static final int MAX_SEARCH_RESPONSE_SIZE = 4 * 1024 * 1024;
	private static final int SEARCH_BATCH_SIZE = 100;
	
	public NpmHandler(@NonNull Services services) {
		super(services);
	}
	
	/**
	 * Joins {@code @scope} and {@code name} segments of unencoded scoped package names.<br>
	 */
	@NonNull
	private static List<String> joinScopes(@NonNull List<String> segments) {
		List<String> result = new ArrayList<>();
		for (int i = 0; i < segments.size(); i++) {
			String segment = segments.get(i);
			if (segment.startsWith("@") && !segment.contains("/") && i + 1 < segments.size()) {
				result.add(segment + "/" + segments.get(++i));
			} else {
				result.add(segment);
			}
		}
		return result;
	}
	
	@NonNull
	private static String tarballName(@NonNull String name, @NonNull String version) {
		String bare = name.contains("/") ? name.substring(name.indexOf('/') + 1) : name;
		return bare + "-" + version + ".tgz";
	}
	
	@NonNull
	private static String revision(@NonNull List<PackageVersionEntity> versions, @NonNull Map<String, String> tags) {
		StringBuilder builder = new StringBuilder();
		for (PackageVersionEntity version : versions) {
			builder.append(version.version()).append(version.metadata().hashCode()).append(';');
		}
		builder.append(tags);
		return versions.size() + "-" + BlobStore.sha256Hex(builder.toString()).substring(0, 16);
	}
	
	/**
	 * Returns the tarball of a version, a single attachment with another name is only taken if a single version is published.<br>
	 */
	private static byte @NonNull [] findAttachment(@NonNull JsonNode attachments, @NonNull String name, @NonNull String version, boolean singleVersion) {
		JsonNode attachment = attachments.get(name + "-" + version + ".tgz");
		if (attachment == null) {
			attachment = attachments.get(tarballName(name, version));
		}
		if (attachment == null && singleVersion && attachments.size() == 1) {
			attachment = attachments.values().iterator().next();
		}
		if (attachment == null) {
			throw npmError(400, "Missing tarball attachment for version " + version);
		}
		String data = Json.text(attachment, "data");
		if (data == null) {
			throw npmError(400, "Missing tarball data for version " + version);
		}
		byte[] tarball;
		try {
			tarball = Base64.getDecoder().decode(data);
		} catch (IllegalArgumentException e) {
			throw npmError(400, "Invalid base64 tarball data");
		}
		JsonNode length = attachment.get("length");
		if (length != null && length.isNumber() && length.asLong() != tarball.length) {
			throw npmError(400, "Attachment length does not match uploaded content");
		}
		return tarball;
	}
	
	@NonNull
	private static JsonNode parseBody(byte @NonNull [] body) {
		try {
			return Json.parse(body);
		} catch (JacksonException e) {
			throw npmError(400, "Invalid json body");
		}
	}
	
	@NonNull
	private static ObjectNode ok() {
		ObjectNode node = Json.object();
		node.put("ok", true);
		return node;
	}
	
	@NonNull
	private static HttpError npmError(int status, @NonNull String message) {
		ObjectNode node = Json.object();
		node.put("error", message);
		return HttpError.json(status, message, Json.write(node));
	}
	
	private static int parseInt(@Nullable String value, int defaultValue) {
		try {
			return value == null ? defaultValue : Math.max(0, Integer.parseInt(value));
		} catch (NumberFormatException e) {
			return defaultValue;
		}
	}
	
	@NonNull
	private static JsonNode latestManifest(@NonNull List<PackageVersionEntity> versions, @NonNull Map<String, String> tags) {
		String latest = tags.get("latest");
		for (PackageVersionEntity version : versions) {
			if (version.version().equals(latest)) {
				return Json.parseObject(version.metadata());
			}
		}
		return Json.parseObject(versions.getLast().metadata());
	}
	
	@Override
	@NonNull
	public RepositoryType type() {
		return RepositoryType.NPM;
	}
	
	@Override
	@NonNull
	protected String challenge(@NonNull Context ctx, @NonNull RepositoryEntity repository) {
		return "Bearer realm=\"" + repository.name() + "\"";
	}
	
	@Override
	public void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		List<String> segments = joinScopes(Requests.decodedSegments(rawPath));
		String method = Requests.method(ctx);
		RepositoryClass kind = this.classOf(repository);
		boolean read = "GET".equals(method) || "HEAD".equals(method);
		// Signing in and out works on every registry, npm login against a virtual registry is how its users get a token
		boolean account = segments.size() >= 2 && "-".equals(segments.getFirst()) && "user".equals(segments.get(1));
		if (kind != RepositoryClass.LOCAL && !read && !account) {
			this.authorizeAny(ctx, repository, AccessLevel.READ);
			throw readOnly();
		}
		
		if (segments.isEmpty()) {
			this.authorizeAny(ctx, repository, AccessLevel.READ);
			ObjectNode root = Json.object();
			root.put("db_name", repository.name());
			json(ctx, 200, root);
			return;
		}
		if ("-".equals(segments.getFirst())) {
			this.special(ctx, repository, segments.subList(1, segments.size()), method);
			return;
		}
		
		String name = segments.getFirst();
		if (!NAME.matcher(name).matches()) {
			throw npmError(400, "Invalid package name: " + name);
		}
		List<String> rest = segments.subList(1, segments.size());
		
		if (rest.isEmpty()) {
			switch (method) {
				case "GET", "HEAD" -> {
					if (kind == RepositoryClass.LOCAL) {
						this.packument(ctx, repository, name);
					} else {
						this.proxyPackument(ctx, repository, kind, name);
					}
				}
				case "PUT" -> this.publishOrUpdate(ctx, repository, name, false);
				default -> throw HttpError.methodNotAllowed();
			}
		} else if (rest.size() == 2 && "-rev".equals(rest.getFirst())) {
			switch (method) {
				case "PUT" -> this.publishOrUpdate(ctx, repository, name, true);
				case "DELETE" -> this.unpublishAll(ctx, repository, name);
				default -> throw HttpError.methodNotAllowed();
			}
		} else if (rest.size() == 2 && "-".equals(rest.getFirst())) {
			if (!"GET".equals(method) && !"HEAD".equals(method)) {
				throw HttpError.methodNotAllowed();
			}
			Principal principal = this.authorize(ctx, repository, AccessLevel.READ, name);
			if (!this.serveTarball(ctx, repository, kind, principal, name, rest.get(1))) {
				throw npmError(404, "Not found");
			}
		} else if (rest.size() == 4 && "-".equals(rest.getFirst()) && "-rev".equals(rest.get(2)) && "DELETE".equals(method)) {
			this.authorize(ctx, repository, AccessLevel.DELETE, name);
			this.services.artifacts().delete(repository.name(), name + "/-/" + rest.get(1));
			json(ctx, 200, ok());
		} else if (rest.size() == 1 && read) {
			if (kind == RepositoryClass.LOCAL) {
				this.versionManifest(ctx, repository, name, rest.getFirst());
			} else {
				this.proxyVersionManifest(ctx, repository, kind, name, rest.getFirst());
			}
		} else {
			throw npmError(404, "Not found");
		}
	}
	
	private void special(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull List<String> segments, @NonNull String method) throws Exception {
		String first = segments.isEmpty() ? "" : segments.getFirst();
		switch (first) {
			case "ping" -> json(ctx, 200, Json.object());
			case "whoami" -> {
				Principal principal = this.services.auth().requireAuthenticated(ctx, this.challenge(ctx, repository));
				ObjectNode root = Json.object();
				root.put("username", principal.username());
				json(ctx, 200, root);
			}
			case "user" -> this.user(ctx, repository, segments.subList(1, segments.size()), method);
			case "v1" -> {
				if (segments.size() == 2 && "search".equals(segments.get(1))) {
					this.search(ctx, repository);
				} else {
					throw npmError(404, "Not found"); // e.g. /-/v1/login, npm falls back to the legacy login
				}
			}
			case "package" -> this.distTags(ctx, repository, segments.subList(1, segments.size()), method);
			case "npm" -> json(ctx, 200, Json.object()); // audit endpoints, no advisories available
			default -> throw npmError(404, "Not found");
		}
	}
	
	private void user(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull List<String> segments, @NonNull String method) throws Exception {
		if (segments.size() == 2 && "token".equals(segments.get(0)) && "DELETE".equals(method)) {
			String id = this.services.users().deleteTokenBySecret(segments.get(1));
			if (id != null) {
				this.services.tokenUsage().invalidate(id);
				this.services.audit().record(null, AuditService.TOKEN_DELETE, repository.name(), id, Requests.clientIp(ctx, this.services.config()), "npm logout");
			}
			this.services.auth().invalidateCache();
			json(ctx, 200, ok());
			return;
		}
		if (segments.size() != 1 || !segments.getFirst().startsWith("org.couchdb.user:")) {
			throw npmError(404, "Not found");
		}
		String username = segments.getFirst().substring("org.couchdb.user:".length());
		if ("GET".equals(method)) {
			ObjectNode root = Json.object();
			root.put("_id", "org.couchdb.user:" + username);
			root.put("name", username);
			json(ctx, 200, root);
			return;
		}
		if (!"PUT".equals(method)) {
			throw HttpError.methodNotAllowed();
		}
		
		// Parsed before authentication, so only a small body is accepted
		JsonNode body = parseBody(this.services.bodies().json(ctx));
		String name = Json.text(body, "name", username);
		String password = Json.text(body, "password");
		UserEntity user = password == null ? null : this.services.auth().login(ctx, name, password);
		if (user == null) {
			throw npmError(401, "Invalid username or password");
		}
		if (this.services.users().security(user.username()).mfaEnabled()) {
			// npm login would turn the password alone into a token, which skips the second factor
			throw npmError(401, "Two-factor authentication is enabled for this user, create a token in the web ui and add it to .npmrc");
		}
		int days = this.services.config().npmTokenDays();
		Instant expiresAt = days == 0 ? null : Instant.now().plus(days, ChronoUnit.DAYS);
		// Publishing needs WRITE, unpublishing still works with a token of the DELETE level created on the tokens page
		UserService.CreatedToken token = this.services.users().createToken(user.username(), "npm login", AccessLevel.WRITE, expiresAt);
		this.services.audit().record(user.username(), AuditService.TOKEN_CREATE, repository.name(), token.token().id(), Requests.clientIp(ctx, this.services.config()), "user=" + user.username() + ", level=WRITE, npm login");
		ObjectNode root = ok();
		root.put("id", "org.couchdb.user:" + user.username());
		root.put("token", token.secret());
		json(ctx, 201, root);
	}
	
	private void search(@NonNull Context ctx, @NonNull RepositoryEntity repository) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
		String text = Objects.requireNonNullElse(ctx.queryParam("text"), "").toLowerCase(Locale.ROOT).strip();
		int size = Math.min(parseInt(ctx.queryParam("size"), 20), MAX_SEARCH_SIZE);
		int from = parseInt(ctx.queryParam("from"), 0);
		ObjectNode result = switch (this.classOf(repository)) {
			case LOCAL -> this.searchNode(repository, access, text, from, size);
			case REMOTE -> {
				ObjectNode upstream = this.remoteSearch(repository, access, text, from, size);
				if (upstream == null) {
					throw npmError(502, "The upstream of " + repository.name() + " did not answer the search");
				}
				yield upstream;
			}
			case VIRTUAL -> this.virtualSearch(repository, access, text, from, size);
		};
		json(ctx, 200, result);
	}
	
	/**
	 * Searches the packages of a local repository the caller may read, the others are neither found nor counted.<br>
	 */
	@NonNull
	private ObjectNode searchNode(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull String text, int from, int size) throws Exception {
		// Versions and tags are loaded for a batch of packages at a time, only the requested page is kept in memory
		List<SearchHit> page = new ArrayList<>();
		int total = 0;
		// Packages the caller may not read are neither found nor counted
		List<String> names = this.services.packages().packageNames(repository.name()).stream().filter(name -> access.allows(AccessLevel.READ, name)).toList();
		for (int start = 0; start < names.size(); start += SEARCH_BATCH_SIZE) {
			List<String> batch = names.subList(start, Math.min(names.size(), start + SEARCH_BATCH_SIZE));
			Map<String, List<PackageVersionEntity>> versionsByName = this.services.packages().versions(repository.name(), batch);
			Map<String, Map<String, String>> tagsByName = this.services.packages().tags(repository.name(), batch);
			for (String packageName : batch) {
				List<PackageVersionEntity> versions = versionsByName.getOrDefault(packageName, List.of());
				if (versions.isEmpty()) {
					continue;
				}
				boolean onPage = total >= from && page.size() < size;
				boolean nameMatches = text.isEmpty() || packageName.contains(text);
				// The manifest is only parsed when it is searched or shown
				JsonNode manifest = nameMatches && !onPage ? null : latestManifest(versions, tagsByName.getOrDefault(packageName, Map.of()));
				if (nameMatches || manifest.toString().toLowerCase(Locale.ROOT).contains(text)) {
					if (onPage) {
						page.add(new SearchHit(packageName, versions, manifest));
					}
					total++;
				}
			}
		}
		
		ObjectNode root = Json.object();
		ArrayNode objects = root.putArray("objects");
		for (SearchHit hit : page) {
			JsonNode manifest = hit.manifest();
			ObjectNode object = objects.addObject();
			ObjectNode pkg = object.putObject("package");
			pkg.put("name", hit.name());
			pkg.put("version", Json.text(manifest, "version", ""));
			pkg.put("description", Json.text(manifest, "description", ""));
			pkg.put("date", DateTimeFormatter.ISO_INSTANT.format(hit.versions().getLast().createdAt()));
			if (manifest.has("keywords")) {
				pkg.set("keywords", manifest.get("keywords"));
			}
			pkg.putObject("links");
			String publisher = Objects.requireNonNullElse(hit.versions().getLast().createdBy(), "unknown");
			pkg.putObject("publisher").put("username", publisher).put("email", "");
			pkg.putArray("maintainers").addObject().put("username", publisher).put("email", "");
			ObjectNode score = object.putObject("score");
			score.put("final", 1.0);
			score.putObject("detail").put("quality", 1.0).put("popularity", 1.0).put("maintenance", 1.0);
			object.put("searchScore", 1.0);
		}
		root.put("total", total);
		root.put("time", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
		return root;
	}
	
	private void distTags(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull List<String> segments, @NonNull String method) throws Exception {
		if (segments.size() < 2 || !"dist-tags".equals(segments.get(1)) || segments.size() > 3) {
			throw npmError(404, "Not found");
		}
		String name = segments.getFirst();
		if (segments.size() == 2) {
			if (!"GET".equals(method)) {
				throw HttpError.methodNotAllowed();
			}
			Principal principal = this.authorize(ctx, repository, AccessLevel.READ, name);
			RepositoryClass kind = this.classOf(repository);
			if (kind != RepositoryClass.LOCAL) {
				ObjectNode packument = this.proxiedPackument(ctx, repository, kind, principal, name, true);
				if (packument == null) {
					throw npmError(404, "Not found");
				}
				json(ctx, 200, packument.path("dist-tags").isObject() ? packument.get("dist-tags") : Json.object());
				return;
			}
			this.requireVersions(repository, name);
			json(ctx, 200, this.services.packages().tags(repository.name(), name));
			return;
		}
		
		String tag = segments.get(2);
		this.authorize(ctx, repository, AccessLevel.WRITE, name);
		this.requireVersions(repository, name);
		switch (method) {
			case "PUT", "POST" -> {
				if (!TAG.matcher(tag).matches()) {
					throw npmError(400, "Invalid tag name: " + tag);
				}
				JsonNode body = parseBody(this.services.bodies().json(ctx));
				String version = body.isString() ? body.asString() : null;
				if (version == null || this.services.packages().get(repository.name(), name, version) == null) {
					throw npmError(404, "Version not found: " + version);
				}
				this.services.packages().setTag(repository.name(), name, tag, version);
			}
			case "DELETE" -> {
				if ("latest".equals(tag)) {
					throw npmError(400, "Can not delete the latest tag");
				}
				this.services.packages().deleteTag(repository.name(), name, tag);
			}
			default -> throw HttpError.methodNotAllowed();
		}
		json(ctx, 200, this.services.packages().tags(repository.name(), name));
	}
	
	@NonNull
	private List<PackageVersionEntity> requireVersions(@NonNull RepositoryEntity repository, @NonNull String name) throws Exception {
		List<PackageVersionEntity> versions = this.services.packages().versions(repository.name(), name);
		if (versions.isEmpty()) {
			throw npmError(404, "Not found");
		}
		return versions;
	}
	
	private void packument(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String name) throws Exception {
		this.authorize(ctx, repository, AccessLevel.READ, name);
		ObjectNode packument = this.localPackument(repository, name, this.repositoryUrl(ctx, repository));
		if (packument == null) {
			throw npmError(404, "Not found");
		}
		json(ctx, 200, packument);
	}
	
	/**
	 * Builds the packument of a package of a local repository.<br>
	 *
	 * @param base The url of the registry the tarball urls point to, the repository itself or a virtual repository it is a member of
	 * @return The packument, null if the package has no version
	 */
	@Nullable
	private ObjectNode localPackument(@NonNull RepositoryEntity repository, @NonNull String name, @NonNull String base) throws Exception {
		List<PackageVersionEntity> versions = this.services.packages().versions(repository.name(), name);
		if (versions.isEmpty()) {
			return null;
		}
		Map<String, String> tags = this.services.packages().tags(repository.name(), name);
		String tarballBase = base + "/" + name + "/-/";
		
		ObjectNode root = Json.object();
		root.put("_id", name);
		root.put("_rev", revision(versions, tags));
		root.put("name", name);
		ObjectNode distTags = root.putObject("dist-tags");
		tags.forEach(distTags::put);
		
		ObjectNode versionsNode = root.putObject("versions");
		ObjectNode time = Json.object();
		time.put("created", DateTimeFormatter.ISO_INSTANT.format(versions.getFirst().createdAt()));
		time.put("modified", DateTimeFormatter.ISO_INSTANT.format(versions.getLast().createdAt()));
		ObjectNode latest = null;
		for (PackageVersionEntity version : versions) {
			ObjectNode manifest = this.manifest(version, tarballBase);
			versionsNode.set(version.version(), manifest);
			time.put(version.version(), DateTimeFormatter.ISO_INSTANT.format(version.createdAt()));
			if (version.version().equals(tags.get("latest"))) {
				latest = manifest;
			}
		}
		if (latest == null) {
			latest = (ObjectNode) versionsNode.get(versions.getLast().version());
		}
		root.set("time", time);
		for (String field : DESCRIPTIVE_FIELDS) {
			if (latest.has(field)) {
				root.set(field, latest.get(field));
			}
		}
		return root;
	}
	
	private void versionManifest(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String name, @NonNull String versionOrTag) throws Exception {
		this.authorize(ctx, repository, AccessLevel.READ, name);
		String version = this.services.packages().tags(repository.name(), name).getOrDefault(versionOrTag, versionOrTag);
		PackageVersionEntity entity = this.services.packages().get(repository.name(), name, version);
		if (entity == null) {
			throw npmError(404, "Not found");
		}
		json(ctx, 200, this.manifest(entity, this.repositoryUrl(ctx, repository) + "/" + name + "/-/"));
	}
	
	@NonNull
	private ObjectNode manifest(@NonNull PackageVersionEntity version, @NonNull String tarballBase) {
		ObjectNode manifest = Json.parseObject(version.metadata());
		ObjectNode dist = manifest.has("dist") && manifest.get("dist").isObject() ? (ObjectNode) manifest.get("dist") : manifest.putObject("dist");
		dist.put("tarball", tarballBase + tarballName(version.packageName(), version.version()));
		return manifest;
	}
	
	private void publishOrUpdate(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String name, boolean revision) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.WRITE, name);
		this.services.bodies().withPackageBody(ctx, data -> {
			JsonNode body = parseBody(data);
			if (!body.isObject()) {
				throw npmError(400, "Invalid package document");
			}
			String bodyName = Json.text(body, "name", name);
			if (!bodyName.equals(name)) {
				throw npmError(400, "Package name in body (" + bodyName + ") does not match url (" + name + ")");
			}
			
			JsonNode attachments = body.get("_attachments");
			if (attachments != null && attachments.isObject() && !attachments.isEmpty()) {
				this.publish(ctx, repository, name, (ObjectNode) body, principal);
			} else {
				this.update(ctx, repository, name, (ObjectNode) body, revision);
			}
			return null;
		});
	}
	
	private void publish(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String name, @NonNull ObjectNode body, @Nullable Principal principal) throws Exception {
		JsonNode versionsNode = body.get("versions");
		if (versionsNode == null || !versionsNode.isObject() || versionsNode.isEmpty()) {
			throw npmError(400, "No versions to publish");
		}
		
		// Store the tarballs first, then record all versions and tags in one transaction so a failed or concurrent publish
		// leaves no partially published package behind
		Map<String, ObjectNode> manifests = new LinkedHashMap<>();
		Map<String, StoredBlob> blobs = new HashMap<>();
		try {
			for (Map.Entry<String, JsonNode> entry : versionsNode.properties()) {
				String version = entry.getKey();
				if (!(entry.getValue() instanceof ObjectNode manifest)) {
					throw npmError(400, "Invalid version manifest for " + version);
				}
				byte[] tarball = findAttachment(body.get("_attachments"), name, version, versionsNode.size() == 1);
				StoredBlob blob = this.services.artifacts().upload(tarball);
				blobs.put(version, blob);
				manifests.put(version, this.prepareManifest(repository, name, version, manifest, blob, body.get("readme")));
			}
		} catch (RuntimeException e) {
			this.releaseUploads(repository, blobs.values());
			throw e;
		}
		this.commitVersions(repository, name, manifests, blobs, body.get("dist-tags"), principal);
		
		List<PackageVersionEntity> versions = this.services.packages().versions(repository.name(), name);
		ObjectNode response = ok();
		response.put("id", name);
		response.put("rev", revision(versions, this.services.packages().tags(repository.name(), name)));
		json(ctx, 201, response);
	}
	
	/**
	 * Checks the manifest of a published version and completes it with the digests of its tarball, as the registry stores it.<br>
	 *
	 * @param readme The README of the publish document, kept if the manifest has none
	 */
	@NonNull
	private ObjectNode prepareManifest(@NonNull RepositoryEntity repository, @NonNull String name, @NonNull String version, @NonNull ObjectNode manifest, @NonNull StoredBlob blob, @Nullable JsonNode readme) throws Exception {
		if (!SEMVER.matcher(version).matches()) {
			throw npmError(400, "Invalid version: " + version + ", versions must be valid semver");
		}
		String manifestName = Json.text(manifest, "name", name);
		String manifestVersion = Json.text(manifest, "version", version);
		if (!manifestName.equals(name) || !manifestVersion.equals(version)) {
			throw npmError(400, "Manifest " + manifestName + "@" + manifestVersion + " does not match " + name + "@" + version);
		}
		manifest.put("name", name);
		manifest.put("version", version);
		// The public registry answers a publish over an existing version with 403, npm retries a 409 as a revision conflict
		if (this.services.packages().get(repository.name(), name, version) != null) {
			throw npmError(403, "cannot modify pre-existing version: " + version);
		}
		
		ObjectNode dist = manifest.has("dist") && manifest.get("dist").isObject() ? (ObjectNode) manifest.get("dist") : manifest.putObject("dist");
		String shasum = blob.sha1();
		String integrity = "sha512-" + Base64.getEncoder().encodeToString(HexFormat.of().parseHex(blob.sha512()));
		String declaredShasum = Json.text(dist, "shasum");
		String declaredIntegrity = Json.text(dist, "integrity");
		if ((declaredShasum != null && !declaredShasum.equalsIgnoreCase(shasum)) || (declaredIntegrity != null && declaredIntegrity.startsWith("sha512-") && !declaredIntegrity.equals(integrity))) {
			throw npmError(400, "Declared digest does not match uploaded content");
		}
		dist.put("shasum", shasum);
		dist.put("integrity", integrity);
		dist.remove("tarball");
		if (!manifest.has("readme") && readme != null) {
			manifest.set("readme", readme);
		}
		manifest.remove("_id");
		manifest.put("_id", name + "@" + version);
		return manifest;
	}
	
	/**
	 * Records the versions with their tarballs and the dist tags in one transaction, the blobs are released if it fails.<br>
	 * A tag can only point to a version that exists, and {@code latest} is set to the highest published version if the package has none.<br>
	 */
	private void commitVersions(@NonNull RepositoryEntity repository, @NonNull String name, @NonNull Map<String, ObjectNode> manifests, @NonNull Map<String, StoredBlob> blobs,
								@Nullable JsonNode distTags, @Nullable Principal principal) throws Exception {
		try {
			this.services.artifacts().transaction(work -> {
				for (Map.Entry<String, ObjectNode> entry : manifests.entrySet()) {
					String version = entry.getKey();
					if (this.services.packages().get(work, repository.name(), name, version) != null) {
						throw npmError(403, "cannot modify pre-existing version: " + version);
					}
					this.services.artifacts().put(work, repository.name(), name + "/-/" + tarballName(name, version), blobs.get(version), "application/octet-stream", name, version, null, username(principal));
					this.services.packages().create(work, repository.name(), name, version, Json.write(entry.getValue()), username(principal));
				}
				
				Map<String, String> tags = this.services.packages().tags(work, repository.name(), name);
				Set<String> known = new HashSet<>(manifests.keySet());
				this.services.packages().versions(work, repository.name(), name).forEach(version -> known.add(version.version()));
				if (distTags != null && distTags.isObject()) {
					for (Map.Entry<String, JsonNode> entry : distTags.properties()) {
						// A tag can only point to a version that exists, otherwise clients resolving it would fail
						if (entry.getValue().isString() && known.contains(entry.getValue().asString()) && TAG.matcher(entry.getKey()).matches()) {
							this.services.packages().setTag(work, repository.name(), name, entry.getKey(), entry.getValue().asString());
							tags.put(entry.getKey(), entry.getValue().asString());
						}
					}
				}
				if (!tags.containsKey("latest")) {
					this.services.packages().setTag(work, repository.name(), name, "latest", manifests.keySet().stream().max(Versions.SEMVER).orElseThrow());
				}
				return null;
			});
		} catch (RuntimeException | SqlException e) {
			this.releaseUploads(repository, blobs.values());
			if (SqlErrors.isUniqueViolation(e)) {
				throw npmError(403, "cannot modify pre-existing version, it was published concurrently");
			}
			throw e;
		}
	}
	
	/**
	 * Publishes a tarball of the web ui like {@code npm publish}, the manifest is the {@code package.json} of the tarball
	 * and its README becomes the {@code readme} of the version. The field {@code tag} names the dist tag, {@code latest} by default.<br>
	 */
	@Override
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		RepositoryEntity repository = upload.repository();
		Upload.Part file = upload.requireFile("file");
		Map<String, byte[]> entries;
		try {
			entries = this.services.artifacts().blobStore().withLocalFile(file.blob().sha256(), path -> PackageArchive.tar(path,
				entry -> PackageArchive.depth(entry) == 1 && ("package.json".equals(PackageArchive.fileName(entry)) || PackageDocuments.readmeRank(PackageArchive.fileName(entry)) >= 0), MAX_PACKAGE_JSON_SIZE));
		} catch (java.io.IOException e) {
			throw HttpError.badRequest(file.fileName() + " is not a readable npm tarball: " + e.getMessage());
		}
		byte[] packageJson = entries.entrySet().stream().filter(entry -> "package.json".equals(PackageArchive.fileName(entry.getKey()))).map(Map.Entry::getValue).findFirst().orElse(null);
		if (packageJson == null) {
			throw HttpError.badRequest(file.fileName() + " contains no package.json, build it with npm pack");
		}
		if (packageJson.length > MAX_PACKAGE_JSON_SIZE) {
			throw HttpError.badRequest("The package.json of " + file.fileName() + " is too large");
		}
		ObjectNode manifest;
		try {
			JsonNode parsed = Json.parse(packageJson);
			if (!(parsed instanceof ObjectNode object)) {
				throw HttpError.badRequest("The package.json of " + file.fileName() + " is not a json object");
			}
			manifest = object;
		} catch (JacksonException e) {
			throw HttpError.badRequest("The package.json of " + file.fileName() + " is not valid json");
		}
		String name = Json.text(manifest, "name");
		String version = Json.text(manifest, "version");
		if (name == null || !NAME.matcher(name).matches()) {
			throw HttpError.badRequest("Invalid package name in package.json: " + name);
		}
		if (version == null) {
			throw HttpError.badRequest("The package.json of " + file.fileName() + " has no version");
		}
		if (!upload.access().allows(AccessLevel.WRITE, name)) {
			throw upload.access().forbidden(AccessLevel.WRITE, name);
		}
		String tag = Objects.requireNonNullElse(upload.field("tag"), "latest");
		if (!TAG.matcher(tag).matches()) {
			throw HttpError.badRequest("Invalid dist tag: " + tag);
		}
		String path = name + "/-/" + tarballName(name, version);
		FileEntity existing = this.services.artifacts().get(repository.name(), path);
		if (existing != null && existing.sha256().equals(file.blob().sha256())) {
			return new Upload.Result(name, version, List.of(path), false);
		}
		// npm answers 403 like the public registry, the management api answers a conflict like for the other types
		if (this.services.packages().get(repository.name(), name, version) != null) {
			throw HttpError.conflict("Version " + version + " of " + name + " already exists, published versions are immutable");
		}
		entries.entrySet().stream().filter(entry -> PackageDocuments.readmeRank(PackageArchive.fileName(entry.getKey())) >= 0)
			.min(Comparator.comparingInt(entry -> PackageDocuments.readmeRank(PackageArchive.fileName(entry.getKey()))))
			.filter(entry -> entry.getValue().length <= MAX_PACKAGE_JSON_SIZE)
			.ifPresent(entry -> {
				manifest.put("readme", new String(entry.getValue(), java.nio.charset.StandardCharsets.UTF_8));
				manifest.put("readmeFilename", PackageArchive.fileName(entry.getKey()));
			});
		try {
			ObjectNode prepared = this.prepareManifest(repository, name, version, manifest, file.blob(), null);
			this.commitVersions(repository, name, Map.of(version, prepared), Map.of(version, file.blob()), Json.object().put(tag, version), upload.access().principal());
		} catch (HttpError e) {
			// The errors of the registry are json for npm, the management api answers its own error object
			throw HttpError.of(e.status(), e.getMessage());
		}
		return new Upload.Result(name, version, List.of(path), true);
	}
	
	/**
	 * Promotes a version with the dist tags of the source that point to it.<br>
	 */
	@Override
	protected @NonNull PromotedVersion planPromotion(@NonNull Promotion promotion, @NonNull String packageName, @NonNull String version) throws Exception {
		PromotedVersion plan = super.planPromotion(promotion, packageName, version);
		Map<String, String> tags = new LinkedHashMap<>();
		this.services.packages().tags(promotion.source().repository().name(), packageName).forEach((tag, target) -> {
			if (target.equals(version)) {
				tags.put(tag, target);
			}
		});
		return plan.withTags(tags);
	}
	
	/**
	 * Sets the dist tags of the source in the target. {@code latest} only moves forward: it points to the promoted version if the target has none
	 * or if the version is a release above the current one, so promoting an older version or a pre-release does not change what installs resolve.<br>
	 */
	@Override
	protected boolean promoteTags(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		String target = promotion.target().repository().name();
		String name = Objects.requireNonNull(plan.packageName());
		String version = Objects.requireNonNull(plan.version());
		Map<String, String> current = this.services.packages().tags(work, target, name);
		boolean changed = false;
		for (String tag : plan.tags().keySet()) {
			if (!"latest".equals(tag) && !version.equals(current.get(tag))) {
				this.services.packages().setTag(work, target, name, tag, version);
				changed = true;
			}
		}
		String latest = current.get("latest");
		boolean release = !version.split("\\+", 2)[0].contains("-");
		if (latest == null || (!latest.equals(version) && release && Versions.SEMVER.compare(version, latest) > 0)) {
			this.services.packages().setTag(work, target, name, "latest", version);
			changed = true;
		}
		return changed;
	}
	
	/**
	 * Deletes a moved version from the source, {@code latest} then points to the highest remaining version.<br>
	 */
	@Override
	protected void removePromoted(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		super.removePromoted(work, promotion, plan);
		String source = promotion.source().repository().name();
		String name = Objects.requireNonNull(plan.packageName());
		List<String> remaining = this.services.packages().versions(work, source, name).stream().map(PackageVersionEntity::version).toList();
		if (!remaining.isEmpty() && !this.services.packages().tags(work, source, name).containsKey("latest")) {
			this.services.packages().setTag(work, source, name, "latest", remaining.stream().max(Versions.SEMVER).orElseThrow());
		}
	}
	
	/**
	 * Updates the metadata of existing versions (deprecation) and, for revision updates, removes versions missing in the body (unpublish).<br>
	 */
	private void update(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String name, @NonNull ObjectNode body, boolean revision) throws Exception {
		List<PackageVersionEntity> versions = this.requireVersions(repository, name);
		JsonNode versionsNode = body.get("versions");
		if (versionsNode == null || !versionsNode.isObject()) {
			throw npmError(400, "Missing versions");
		}
		
		List<PackageVersionEntity> removed = new ArrayList<>();
		for (PackageVersionEntity version : versions) {
			if (versionsNode.get(version.version()) == null && revision) {
				removed.add(version);
			}
		}
		if (!removed.isEmpty()) {
			this.authorize(ctx, repository, AccessLevel.DELETE, name);
		}
		
		JsonNode distTags = body.get("dist-tags");
		this.services.artifacts().transaction(work -> {
			this.applyUpdate(work, repository, name, versions, versionsNode, distTags, removed, revision);
			return null;
		});
		
		ObjectNode response = ok();
		response.put("id", name);
		json(ctx, 201, response);
	}
	
	private void applyUpdate(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String name, @NonNull List<PackageVersionEntity> versions, @NonNull JsonNode versionsNode, @Nullable JsonNode distTags, @NonNull List<PackageVersionEntity> removed, boolean revision) throws SqlException {
		for (PackageVersionEntity version : versions) {
			JsonNode updated = versionsNode.get(version.version());
			if (updated == null) {
				continue;
			}
			ObjectNode manifest = Json.parseObject(version.metadata());
			JsonNode deprecated = updated.get("deprecated");
			boolean changed;
			if (deprecated != null && deprecated.isString() && !deprecated.asString().isEmpty()) {
				changed = !deprecated.asString().equals(Json.text(manifest, "deprecated"));
				manifest.put("deprecated", deprecated.asString());
			} else {
				changed = manifest.remove("deprecated") != null;
			}
			if (changed) {
				this.services.packages().updateMetadata(work, repository.name(), name, version.version(), Json.write(manifest));
			}
		}
		
		for (PackageVersionEntity version : removed) {
			this.services.packages().delete(work, repository.name(), name, version.version());
			this.services.artifacts().deleteVersion(work, repository.name(), name, version.version());
		}
		
		Set<String> remaining = new HashSet<>();
		for (PackageVersionEntity version : this.services.packages().versions(work, repository.name(), name)) {
			remaining.add(version.version());
		}
		Map<String, String> tags = this.services.packages().tags(work, repository.name(), name);
		if (revision && distTags != null && distTags.isObject()) {
			for (String tag : tags.keySet()) {
				if (!distTags.has(tag)) {
					this.services.packages().deleteTag(work, repository.name(), name, tag);
				}
			}
		}
		if (distTags != null && distTags.isObject()) {
			for (Map.Entry<String, JsonNode> entry : distTags.properties()) {
				String version = entry.getValue().asString();
				if (remaining.contains(version) && TAG.matcher(entry.getKey()).matches()) {
					this.services.packages().setTag(work, repository.name(), name, entry.getKey(), version);
				}
			}
		}
		for (Map.Entry<String, String> tag : this.services.packages().tags(work, repository.name(), name).entrySet()) {
			if (!remaining.contains(tag.getValue())) {
				this.services.packages().deleteTag(work, repository.name(), name, tag.getKey());
			}
		}
		if (!remaining.isEmpty() && !this.services.packages().tags(work, repository.name(), name).containsKey("latest")) {
			this.services.packages().setTag(work, repository.name(), name, "latest", remaining.stream().max(Versions.SEMVER).orElseThrow());
		}
	}
	
	private void unpublishAll(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String name) throws Exception {
		this.authorize(ctx, repository, AccessLevel.DELETE, name);
		List<PackageVersionEntity> versions = this.requireVersions(repository, name);
		this.services.artifacts().transaction(work -> {
			for (PackageVersionEntity version : versions) {
				this.services.packages().delete(work, repository.name(), name, version.version());
				this.services.artifacts().deleteVersion(work, repository.name(), name, version.version());
			}
			this.services.packages().deleteTags(work, repository.name(), name);
			return null;
		});
		json(ctx, 200, ok());
	}
	
	private void releaseUploads(@NonNull RepositoryEntity repository, @NonNull Collection<StoredBlob> blobs) throws SqlException {
		this.services.artifacts().releaseBlobs(blobs.stream().map(blob -> PathRepositoryHandler.fakeFile(repository, blob)).toList());
	}
	
	//region Remote and virtual registries
	
	/**
	 * Whether the client asked for the abbreviated packument, which npm uses for installs.<br>
	 */
	private static boolean wantsAbbreviated(@NonNull Context ctx) {
		return Requests.accepts(ctx, ABBREVIATED_TYPE);
	}
	
	/**
	 * Encodes a package name for the url of an upstream registry, the slash of a scoped name is encoded as the public registry expects it.<br>
	 */
	@NonNull
	private static String encodeName(@NonNull String name) {
		return name.startsWith("@") ? "@" + ProxyService.encodeSegment(name.substring(1)) : ProxyService.encodeSegment(name);
	}
	
	/**
	 * Returns the file name of an upstream tarball url, its last path segment.<br>
	 *
	 * @return The file name, null if the url has no file name that is valid in a tarball path
	 */
	@Nullable
	static String tarballFile(@Nullable String url) {
		if (url == null) {
			return null;
		}
		String path;
		try {
			path = URI.create(url).getPath();
		} catch (IllegalArgumentException e) {
			return null;
		}
		if (path == null) {
			return null;
		}
		String file = path.substring(path.lastIndexOf('/') + 1);
		return TARBALL_FILE.matcher(file).matches() ? file : null;
	}
	
	/**
	 * Merges the packuments of the members of a virtual registry that have the package, in their resolution order.<br>
	 * <p>
	 *     The versions are the union of all versions and the first member that has a version wins, so its manifest, tarball and checksums go together.
	 *     A dist tag is taken from the first member that has the tag, so a member listed first decides what {@code latest} means,
	 *     instead of a newer version of the same name in a later member, which may be an unrelated public package.
	 *     The description, readme and other root fields are taken from the first member.
	 * </p>
	 */
	@NonNull
	static ObjectNode mergePackuments(@NonNull String name, @NonNull List<ObjectNode> parts) {
		ObjectNode root = Json.object();
		root.put("_id", name);
		root.put("name", name);
		ObjectNode distTags = root.putObject("dist-tags");
		ObjectNode versions = root.putObject("versions");
		ObjectNode time = Json.object();
		String created = null;
		String modified = null;
		for (ObjectNode part : parts) {
			JsonNode partTime = part.path("time");
			for (Map.Entry<String, JsonNode> entry : part.path("versions").properties()) {
				if (!versions.has(entry.getKey()) && entry.getValue().isObject()) {
					versions.set(entry.getKey(), entry.getValue());
					if (partTime.path(entry.getKey()).isString()) {
						time.set(entry.getKey(), partTime.get(entry.getKey()));
					}
				}
			}
			String partCreated = Json.text(partTime, "created");
			String partModified = Json.text(partTime, "modified", Json.text(part, "modified", ""));
			// ISO-8601 timestamps in UTC compare like their text
			created = partCreated != null && (created == null || partCreated.compareTo(created) < 0) ? partCreated : created;
			modified = !partModified.isEmpty() && (modified == null || partModified.compareTo(modified) > 0) ? partModified : modified;
		}
		for (ObjectNode part : parts) {
			for (Map.Entry<String, JsonNode> entry : part.path("dist-tags").properties()) {
				if (!distTags.has(entry.getKey()) && entry.getValue().isString() && versions.has(entry.getValue().asString())) {
					distTags.put(entry.getKey(), entry.getValue().asString());
				}
			}
		}
		if (created != null) {
			time.put("created", created);
		}
		if (modified != null) {
			time.put("modified", modified);
			root.put("modified", modified);
		}
		root.set("time", time);
		for (String field : DESCRIPTIVE_FIELDS) {
			if (parts.getFirst().has(field)) {
				root.set(field, parts.getFirst().get(field));
			}
		}
		root.put("_rev", versions.size() + "-" + BlobStore.sha256Hex(Json.write(versions) + distTags).substring(0, 16));
		return root;
	}
	
	/**
	 * Reduces a packument to the abbreviated form npm uses for installs ({@code application/vnd.npm.install-v1+json}).<br>
	 */
	@NonNull
	static ObjectNode abbreviate(@NonNull ObjectNode packument) {
		ObjectNode root = Json.object();
		root.put("name", Json.text(packument, "name", ""));
		String modified = Json.text(packument, "modified", Json.text(packument.path("time"), "modified"));
		if (modified != null) {
			root.put("modified", modified);
		}
		root.set("dist-tags", packument.path("dist-tags").isObject() ? packument.get("dist-tags") : Json.object());
		ObjectNode versions = root.putObject("versions");
		for (Map.Entry<String, JsonNode> entry : packument.path("versions").properties()) {
			ObjectNode manifest = versions.putObject(entry.getKey());
			for (String field : ABBREVIATED_FIELDS) {
				if (entry.getValue().has(field)) {
					manifest.set(field, entry.getValue().get(field));
				}
			}
		}
		return root;
	}
	
	/**
	 * Fetches the packument of a remote registry from its upstream, the tarball urls still point to the upstream.<br>
	 *
	 * @param abbreviated Whether the abbreviated packument is enough, it is much smaller for packages with many versions
	 * @return The packument and the url it was fetched from, null if the upstream does not have the package
	 */
	@Nullable
	private Upstream upstreamPackument(@NonNull RepositoryEntity repository, @NonNull String name, boolean abbreviated) throws Exception {
		RemoteConfigEntity remote = this.remoteConfig(repository);
		URI uri = URI.create(remote.url() + "/" + encodeName(name));
		Map<String, String> headers = Map.of("Accept", abbreviated ? ABBREVIATED_TYPE + "; q=1.0, application/json; q=0.8" : "application/json");
		RemoteContent.Document document = this.remoteContent.document(repository, remote, (abbreviated ? "packument-abbreviated/" : "packument/") + name, uri, headers, MAX_PACKUMENT_SIZE);
		if (document == null) {
			return null;
		}
		ObjectNode packument = Json.parseObject(document.content());
		if (!packument.path("versions").isObject() || packument.path("versions").isEmpty()) {
			return null;
		}
		return new Upstream(remote, packument, document.uri());
	}
	
	/**
	 * Returns the packument of a remote registry with the tarball urls rewritten to the registry the client asked.<br>
	 *
	 * @param base The url of the registry the tarball urls point to, the repository itself or a virtual repository it is a member of
	 */
	@Nullable
	private ObjectNode remotePackument(@NonNull RepositoryEntity repository, @NonNull String name, @NonNull String base, boolean abbreviated) throws Exception {
		Upstream upstream = this.upstreamPackument(repository, name, abbreviated);
		if (upstream == null) {
			return null;
		}
		ObjectNode packument = upstream.packument();
		packument.remove("_attachments");
		for (Map.Entry<String, JsonNode> entry : packument.path("versions").properties()) {
			if (entry.getValue().path("dist").isObject()) {
				ObjectNode dist = (ObjectNode) entry.getValue().get("dist");
				String file = Objects.requireNonNullElse(tarballFile(Json.text(dist, "tarball")), tarballName(name, entry.getKey()));
				dist.put("tarball", base + "/" + name + "/-/" + file);
			}
		}
		return packument;
	}
	
	/**
	 * Returns the packument of a remote or virtual registry, a virtual registry merges the packuments of the members that allow the caller to read the package.<br>
	 */
	@Nullable
	private ObjectNode proxiedPackument(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String name, boolean abbreviated) throws Exception {
		String base = this.repositoryUrl(ctx, repository);
		if (kind == RepositoryClass.REMOTE) {
			return this.remotePackument(repository, name, base, abbreviated);
		}
		List<ObjectNode> parts = new ArrayList<>();
		for (RepositoryAccess member : this.members(repository, principal, name)) {
			ObjectNode part = this.classOf(member.repository()) == RepositoryClass.LOCAL ? this.localPackument(member.repository(), name, base) : this.remotePackument(member.repository(), name, base, abbreviated);
			if (part != null) {
				parts.add(part);
			}
		}
		return parts.isEmpty() ? null : mergePackuments(name, parts);
	}
	
	private void proxyPackument(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @NonNull String name) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.READ, name);
		boolean abbreviated = wantsAbbreviated(ctx);
		ObjectNode packument = this.proxiedPackument(ctx, repository, kind, principal, name, abbreviated);
		if (packument == null) {
			throw npmError(404, "Not found");
		}
		if (abbreviated) {
			ctx.status(200).contentType(ABBREVIATED_TYPE).result(Json.write(abbreviate(packument)));
		} else {
			json(ctx, 200, packument);
		}
	}
	
	private void proxyVersionManifest(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @NonNull String name, @NonNull String versionOrTag) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.READ, name);
		ObjectNode packument = this.proxiedPackument(ctx, repository, kind, principal, name, false);
		if (packument == null) {
			throw npmError(404, "Not found");
		}
		String version = Json.text(packument.path("dist-tags"), versionOrTag, versionOrTag);
		JsonNode manifest = packument.path("versions").get(version);
		if (manifest == null || !manifest.isObject()) {
			throw npmError(404, "Not found");
		}
		json(ctx, 200, manifest);
	}
	
	/**
	 * Serves a tarball: the stored file of a local registry, the cached or upstream tarball of a remote registry,
	 * or the tarball of the first member of a virtual registry that has it.<br>
	 *
	 * @return true if the request was served
	 */
	private boolean serveTarball(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String name, @NonNull String file) throws Exception {
		switch (kind) {
			case LOCAL -> {
				FileEntity stored = this.services.artifacts().get(repository.name(), name + "/-/" + file);
				if (stored == null) {
					return false;
				}
				this.services.artifacts().serve(ctx, stored, "application/octet-stream");
				return true;
			}
			case REMOTE -> {
				return this.serveRemoteTarball(ctx, repository, name, file);
			}
			case VIRTUAL -> {
				for (RepositoryAccess member : this.members(repository, principal, name)) {
					if (this.serveTarball(ctx, member.repository(), this.classOf(member.repository()), principal, name, file)) {
						return true;
					}
				}
				return false;
			}
		}
		return false;
	}
	
	/**
	 * Serves a tarball of a remote registry, only a tarball its packument links is fetched and it has to match the checksums of the packument.<br>
	 */
	private boolean serveRemoteTarball(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String name, @NonNull String file) throws Exception {
		String path = name + "/-/" + file;
		FileEntity cached = this.services.artifacts().get(repository.name(), path);
		if (cached != null) {
			this.services.artifacts().serve(ctx, cached, "application/octet-stream");
			return true;
		}
		Upstream upstream = this.upstreamPackument(repository, name, true);
		if (upstream == null) {
			return false;
		}
		for (Map.Entry<String, JsonNode> entry : upstream.packument().path("versions").properties()) {
			JsonNode dist = entry.getValue().path("dist");
			String tarball = Json.text(dist, "tarball");
			if (tarball == null || !file.equals(tarballFile(tarball))) {
				continue;
			}
			URI uri;
			try {
				uri = upstream.uri().resolve(tarball);
			} catch (IllegalArgumentException e) {
				return false;
			}
			Map<String, String> digests = new HashMap<>();
			String integrity = Json.text(dist, "integrity");
			String shasum = Json.text(dist, "shasum");
			if (integrity != null && integrity.startsWith("sha512-")) {
				try {
					digests.put("sha512", HexFormat.of().formatHex(Base64.getDecoder().decode(integrity.substring("sha512-".length()))));
				} catch (IllegalArgumentException ignored) {}
			} else if (shasum != null) {
				digests.put("sha1", shasum);
			}
			ObjectNode manifest = ((ObjectNode) entry.getValue()).deepCopy();
			if (manifest.path("dist").isObject()) {
				((ObjectNode) manifest.get("dist")).remove("tarball");
			}
			RemoteContent.CachedVersion version = new RemoteContent.CachedVersion(name, entry.getKey(), Json.write(manifest), null);
			return this.remoteContent.serveArtifact(ctx, repository, upstream.remote(), path, uri, version, digests);
		}
		return false;
	}
	
	/**
	 * Passes a search to the upstream of a remote registry, the packages the caller may not read are removed from the result.<br>
	 *
	 * @return The result, null if the upstream did not answer
	 */
	@Nullable
	private ObjectNode remoteSearch(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull String text, int from, int size) throws Exception {
		RemoteConfigEntity remote = this.remoteConfig(repository);
		String query = "text=" + java.net.URLEncoder.encode(text, java.nio.charset.StandardCharsets.UTF_8) + "&size=" + size + "&from=" + from;
		ObjectNode result;
		try (ProxyService.Response response = this.services.proxy().open(remote, URI.create(remote.url() + "/-/v1/search?" + query), Map.of("Accept", "application/json"))) {
			if (response == null) {
				return null;
			}
			result = Json.parseObject(new String(response.body().readNBytes(MAX_SEARCH_RESPONSE_SIZE), java.nio.charset.StandardCharsets.UTF_8));
		} catch (java.io.IOException e) {
			return null;
		}
		ArrayNode objects = Json.array();
		int removed = 0;
		for (JsonNode object : result.path("objects")) {
			String packageName = Json.text(object.path("package"), "name");
			if (packageName != null && access.allows(AccessLevel.READ, packageName.toLowerCase(Locale.ROOT))) {
				objects.add(object);
			} else {
				removed++;
			}
		}
		result.set("objects", objects);
		result.put("total", Math.max(objects.size(), result.path("total").asInt(objects.size()) - removed));
		return result;
	}
	
	/**
	 * Searches all members of a virtual registry the caller may read and merges the results in the order of the members, a package found in several members
	 * is listed once with the result of the first.<br>
	 */
	@NonNull
	private ObjectNode virtualSearch(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull String text, int from, int size) throws Exception {
		Map<String, JsonNode> objects = new LinkedHashMap<>();
		int total = 0;
		for (RepositoryAccess member : this.members(repository, access.principal())) {
			ObjectNode result = this.classOf(member.repository()) == RepositoryClass.LOCAL ? this.searchNode(member.repository(), member, text, 0, from + size) : this.remoteSearch(member.repository(), member, text, 0, from + size);
			if (result == null) {
				continue;
			}
			total += result.path("total").asInt(0);
			for (JsonNode object : result.path("objects")) {
				String packageName = Json.text(object.path("package"), "name");
				if (packageName == null || !access.allows(AccessLevel.READ, packageName.toLowerCase(Locale.ROOT))) {
					total--;
				} else if (objects.putIfAbsent(packageName, object) != null) {
					total--;
				}
			}
		}
		ObjectNode root = Json.object();
		ArrayNode array = root.putArray("objects");
		objects.values().stream().skip(from).limit(size).forEach(array::add);
		root.put("total", Math.max(total, objects.size()));
		root.put("time", DateTimeFormatter.ISO_INSTANT.format(Instant.now()));
		return root;
	}
	
	/**
	 * A packument fetched from the upstream of a remote registry.<br>
	 *
	 * @param uri The url the packument was fetched from, relative tarball urls resolve against it
	 */
	private record Upstream(@NonNull RemoteConfigEntity remote, @NonNull ObjectNode packument, @NonNull URI uri) {}
	//endregion
	
	private record SearchHit(@NonNull String name, @NonNull List<PackageVersionEntity> versions, @NonNull JsonNode manifest) {}
}
