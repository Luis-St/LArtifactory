package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Cargo alternative registry using the sparse index protocol.<br>
 * Index url: {@code sparse+{base}/cargo/{repo}/index/}<br>
 */
public class CargoHandler extends FormatHandler {
	
	private static final Pattern CRATE_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,63}");
	private static final Pattern CRATE_VERSION = Pattern.compile("[0-9A-Za-z][0-9A-Za-z.+_-]{0,127}");
	private static final int MAX_DOCUMENT_SIZE = 16 * 1024 * 1024;
	/**
	 * The registry of crates.io as the index names it in the dependencies of crates of other registries.<br>
	 */
	private static final String CRATES_IO_INDEX = "https://github.com/rust-lang/crates.io-index";
	
	public CargoHandler(@NonNull Services services) {
		super(services);
	}
	
	/**
	 * Returns the path of the index file of a crate as defined by the Cargo registry index format.<br>
	 */
	public static @NonNull String indexPath(@NonNull String crate) {
		String name = crate.toLowerCase(Locale.ROOT);
		return switch (name.length()) {
			case 1 -> "1/" + name;
			case 2 -> "2/" + name;
			case 3 -> "3/" + name.charAt(0) + "/" + name;
			default -> name.substring(0, 2) + "/" + name.substring(2, 4) + "/" + name;
		};
	}
	
	/**
	 * Translates the publish metadata into an index line.<br>
	 */
	private static @NonNull ObjectNode indexLine(@NonNull JsonNode payload, @NonNull String name, @NonNull String version, @NonNull String checksum) {
		ObjectNode line = Json.object();
		line.put("name", name);
		line.put("vers", version);
		ArrayNode deps = line.putArray("deps");
		JsonNode payloadDeps = payload.get("deps");
		if (payloadDeps != null && payloadDeps.isArray()) {
			for (JsonNode dep : payloadDeps) {
				ObjectNode node = deps.addObject();
				String depName = Json.text(dep, "name", "");
				String explicitName = Json.text(dep, "explicit_name_in_toml");
				node.put("name", explicitName != null ? explicitName : depName);
				node.put("req", Json.text(dep, "version_req", "*"));
				node.set("features", dep.has("features") ? dep.get("features") : Json.array());
				node.put("optional", dep.path("optional").asBoolean(false));
				node.put("default_features", dep.path("default_features").asBoolean(true));
				String target = Json.text(dep, "target");
				if (target == null) {
					node.putNull("target");
				} else {
					node.put("target", target);
				}
				node.put("kind", Json.text(dep, "kind", "normal"));
				String registry = Json.text(dep, "registry");
				if (registry != null) {
					node.put("registry", registry);
				}
				if (explicitName != null) {
					node.put("package", depName);
				}
			}
		}
		line.put("cksum", checksum);
		
		ObjectNode features = line.putObject("features");
		ObjectNode features2 = Json.object();
		JsonNode payloadFeatures = payload.get("features");
		if (payloadFeatures != null && payloadFeatures.isObject()) {
			for (Map.Entry<String, JsonNode> entry : payloadFeatures.properties()) {
				boolean extended = false;
				for (JsonNode value : entry.getValue()) {
					String text = value.asString();
					if (text.startsWith("dep:") || text.contains("?/")) {
						extended = true;
					}
				}
				(extended ? features2 : features).set(entry.getKey(), entry.getValue());
			}
		}
		if (!features2.isEmpty()) {
			line.set("features2", features2);
			line.put("v", 2);
		}
		line.put("yanked", false);
		String links = Json.text(payload, "links");
		if (links != null) {
			line.put("links", links);
		}
		String rustVersion = Json.text(payload, "rust_version");
		if (rustVersion != null) {
			line.put("rust_version", rustVersion);
		}
		ObjectNode publish = Json.object();
		for (String field : List.of("description", "license", "repository", "homepage", "documentation")) {
			String value = Json.text(payload, field);
			if (value != null) {
				publish.put(field, value);
			}
		}
		if (!publish.isEmpty()) {
			line.set("_publish", publish);
		}
		return line;
	}
	
	private static @NonNull String cratePath(@NonNull String crate, @NonNull String version) {
		return "crates/" + crate + "/" + crate + "-" + version + ".crate";
	}
	
	private static @NonNull String canonicalName(@NonNull String crate) {
		return crate.toLowerCase(Locale.ROOT).replace('_', '-');
	}
	
	private static @NonNull String stripBuild(@NonNull String version) {
		int plus = version.indexOf('+');
		return plus < 0 ? version : version.substring(0, plus);
	}
	
	private static @NonNull HttpError cargoError(int status, @NonNull String message) {
		ObjectNode root = Json.object();
		root.putArray("errors").addObject().put("detail", message);
		return HttpError.json(status, message, Json.write(root));
	}
	
	@Override
	public @NonNull RepositoryType type() {
		return RepositoryType.CARGO;
	}
	
	@Override
	protected @NonNull String challenge(@NonNull Context ctx, @NonNull RepositoryEntity repository) {
		return "Cargo login_url=\"" + this.repositoryUrl(ctx, repository) + "/me\"";
	}
	
	@Override
	public void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		List<String> segments = Requests.decodedSegments(rawPath);
		String method = Requests.method(ctx);
		boolean read = "GET".equals(method) || "HEAD".equals(method);
		RepositoryClass kind = this.classOf(repository);
		if (kind != RepositoryClass.LOCAL && !read) {
			this.authorizeAny(ctx, repository, AccessLevel.READ);
			throw readOnly();
		}
		
		if (segments.equals(List.of("config.json")) || segments.equals(List.of("index", "config.json"))) {
			if (!read) {
				throw HttpError.methodNotAllowed();
			}
			// The configuration only contains urls, every caller that can read a part of the registry needs it
			this.authorizeAny(ctx, repository, AccessLevel.READ);
			this.config(ctx, repository);
		} else if (!segments.isEmpty() && "index".equals(segments.getFirst()) && segments.size() >= 3) {
			if (!read) {
				throw HttpError.methodNotAllowed();
			}
			String crate = segments.getLast().toLowerCase(Locale.ROOT);
			Principal principal = this.authorize(ctx, repository, AccessLevel.READ, crate);
			if (!String.join("/", segments.subList(1, segments.size())).toLowerCase(Locale.ROOT).equals(indexPath(crate)) || !CRATE_NAME.matcher(crate).matches()) {
				throw HttpError.notFound();
			}
			List<ObjectNode> lines = this.indexLines(repository, kind, principal, crate);
			if (lines.isEmpty()) {
				throw HttpError.notFound();
			}
			serveIndexFile(ctx, lines);
		} else if (segments.size() >= 3 && segments.subList(0, 3).equals(List.of("api", "v1", "crates"))) {
			this.api(ctx, repository, segments.subList(3, segments.size()), method);
		} else if (segments.equals(List.of("me"))) {
			text(ctx, 200, "Create an api token in LArtifactory (POST /api/tokens) and run: cargo login --registry <name> <token>");
		} else {
			throw HttpError.notFound();
		}
	}
	
	private void api(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull List<String> rest, @NonNull String method) throws Exception {
		if (rest.isEmpty() && "GET".equals(method)) {
			this.search(ctx, repository);
		} else if (rest.equals(List.of("new")) && "PUT".equals(method)) {
			this.publish(ctx, repository);
		} else if (rest.size() == 3 && "download".equals(rest.get(2)) && ("GET".equals(method) || "HEAD".equals(method))) {
			this.download(ctx, repository, rest.get(0).toLowerCase(Locale.ROOT), rest.get(1));
		} else if (rest.size() == 3 && "yank".equals(rest.get(2)) && "DELETE".equals(method)) {
			this.yank(ctx, repository, rest.get(0).toLowerCase(Locale.ROOT), rest.get(1), true);
		} else if (rest.size() == 3 && "unyank".equals(rest.get(2)) && "PUT".equals(method)) {
			this.yank(ctx, repository, rest.get(0).toLowerCase(Locale.ROOT), rest.get(1), false);
		} else if (rest.size() == 2 && "owners".equals(rest.get(1))) {
			this.owners(ctx, repository, rest.getFirst().toLowerCase(Locale.ROOT), method);
		} else {
			throw cargoError(404, "Not found");
		}
	}
	
	private void config(@NonNull Context ctx, @NonNull RepositoryEntity repository) {
		String base = this.repositoryUrl(ctx, repository);
		ObjectNode root = Json.object();
		root.put("dl", base + "/api/v1/crates");
		root.put("api", base);
		if (!repository.publicRead()) {
			root.put("auth-required", true);
		}
		json(ctx, 200, root);
	}
	
	/**
	 * Returns the index lines of a crate: the versions of a local registry, the index file of the upstream of a remote registry,
	 * or the lines of all members of a virtual registry that allow the caller to read the crate.<br>
	 * A virtual registry takes a version from the first member that has it, versions that only differ in their build metadata are one version for Cargo.<br>
	 */
	@NonNull
	private List<ObjectNode> indexLines(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String crate) throws Exception {
		switch (kind) {
			case LOCAL -> {
				List<ObjectNode> lines = new ArrayList<>();
				for (PackageVersionEntity version : this.services.packages().versions(repository.id(), crate)) {
					ObjectNode line = Json.parseObject(version.metadata());
					line.put("yanked", version.yanked());
					line.remove("_publish");
					lines.add(line);
				}
				return lines;
			}
			case REMOTE -> {
				RemoteIndex index = this.remoteIndex(repository, crate);
				return index == null ? List.of() : index.lines();
			}
			case VIRTUAL -> {
				Map<String, ObjectNode> lines = new LinkedHashMap<>();
				for (RepositoryAccess member : this.members(repository, principal, crate)) {
					for (ObjectNode line : this.indexLines(member.repository(), this.classOf(member.repository()), principal, crate)) {
						String version = Json.text(line, "vers");
						if (version != null) {
							lines.putIfAbsent(stripBuild(version), line);
						}
					}
				}
				return List.copyOf(lines.values());
			}
		}
		return List.of();
	}
	
	private static void serveIndexFile(@NonNull Context ctx, @NonNull List<ObjectNode> lines) {
		StringBuilder builder = new StringBuilder();
		for (ObjectNode line : lines) {
			builder.append(Json.write(line)).append('\n');
		}
		// The sparse protocol revalidates index files with conditional requests, a yank changes the content and so the etag
		String etag = "\"" + BlobStore.sha256Hex(builder.toString()) + "\"";
		ctx.header("ETag", etag);
		ctx.header("Cache-Control", "no-cache");
		String ifNoneMatch = ctx.header("If-None-Match");
		if (ifNoneMatch != null && Arrays.stream(ifNoneMatch.split(",")).map(String::strip).anyMatch(value -> value.equals(etag) || value.equals("W/" + etag) || "*".equals(value))) {
			ctx.status(304);
			return;
		}
		ctx.status(200).contentType("text/plain; charset=utf-8").result(builder.toString());
	}
	
	private void download(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String crate, @NonNull String version) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.READ, crate);
		if (!CRATE_NAME.matcher(crate).matches() || !CRATE_VERSION.matcher(version).matches() || !this.serveCrate(ctx, repository, this.classOf(repository), principal, crate, version)) {
			throw cargoError(404, "No such package or version");
		}
	}
	
	/**
	 * Serves a crate: the stored file of a local registry, the cached or upstream crate of a remote registry,
	 * or the crate of the first member of a virtual registry that has the version.<br>
	 *
	 * @return true if the request was served
	 */
	private boolean serveCrate(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String crate, @NonNull String version) throws Exception {
		switch (kind) {
			case LOCAL -> {
				FileEntity file = this.services.artifacts().get(repository.id(), cratePath(crate, version));
				if (file == null) {
					return false;
				}
				this.services.artifacts().serve(ctx, file, "application/octet-stream");
				return true;
			}
			case REMOTE -> {
				return this.serveRemoteCrate(ctx, repository, crate, version);
			}
			case VIRTUAL -> {
				for (RepositoryAccess member : this.members(repository, principal, crate)) {
					if (this.serveCrate(ctx, member.repository(), this.classOf(member.repository()), principal, crate, version)) {
						return true;
					}
				}
				return false;
			}
		}
		return false;
	}
	
	/**
	 * Searches the crates the caller may read, the others are neither found nor counted.<br>
	 */
	private void search(@NonNull Context ctx, @NonNull RepositoryEntity repository) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
		String query = Objects.requireNonNullElse(ctx.queryParam("q"), "").toLowerCase(Locale.ROOT).strip();
		int perPage = 10;
		try {
			perPage = Math.clamp(Integer.parseInt(Objects.requireNonNullElse(ctx.queryParam("per_page"), "10")), 1, 100);
		} catch (NumberFormatException ignored) {}
		ObjectNode result = switch (this.classOf(repository)) {
			case LOCAL -> this.localSearch(repository, access, query, perPage);
			case REMOTE -> this.remoteSearch(repository, access, query, perPage);
			case VIRTUAL -> this.virtualSearch(repository, access, query, perPage);
		};
		if (result == null) {
			throw cargoError(502, "The upstream of " + repository.name() + " did not answer the search");
		}
		json(ctx, 200, result);
	}
	
	@NonNull
	private ObjectNode localSearch(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull String query, int perPage) throws Exception {
		ObjectNode root = Json.object();
		ArrayNode crates = root.putArray("crates");
		int total = 0;
		for (String crate : this.services.packages().packageNames(repository.id())) {
			if ((!query.isEmpty() && !crate.contains(query.replace('_', '-')) && !crate.contains(query)) || !access.allows(AccessLevel.READ, crate)) {
				continue;
			}
			List<PackageVersionEntity> versions = this.services.packages().versions(repository.id(), crate);
			if (versions.isEmpty()) {
				continue;
			}
			total++;
			if (crates.size() >= perPage) {
				continue;
			}
			PackageVersionEntity latest = versions.stream()
				.filter(version -> !version.yanked())
				.max(Comparator.comparing(PackageVersionEntity::version, Versions.SEMVER))
				.orElse(versions.getLast());
			ObjectNode metadata = Json.parseObject(latest.metadata());
			crates.addObject()
				.put("name", Json.text(metadata, "name", crate))
				.put("max_version", latest.version())
				.put("description", Json.text(metadata.path("_publish"), "description", ""));
		}
		root.putObject("meta").put("total", total);
		return root;
	}
	
	//region Remote and virtual registries
	
	/**
	 * Returns the download url of a crate from the {@code dl} template of a registry configuration.<br>
	 * A template without markers is followed by {@code /{crate}/{version}/download}, as the registry index format defines it.<br>
	 */
	@NonNull
	static String downloadUrl(@NonNull String template, @NonNull String crate, @NonNull String version, @NonNull String checksum) {
		List<String> markers = List.of("{crate}", "{version}", "{prefix}", "{lowerprefix}", "{sha256-checksum}");
		if (markers.stream().noneMatch(template::contains)) {
			return template.replaceAll("/+$", "") + "/" + ProxyService.encodeSegment(crate) + "/" + ProxyService.encodeSegment(version) + "/download";
		}
		String prefix = indexPath(crate).substring(0, indexPath(crate).lastIndexOf('/'));
		// The prefix keeps the case of the name, indexPath lowers it
		String casedPrefix = switch (crate.length()) {
			case 1, 2 -> prefix;
			case 3 -> "3/" + crate.charAt(0);
			default -> crate.substring(0, 2) + "/" + crate.substring(2, 4);
		};
		return template.replace("{crate}", ProxyService.encodeSegment(crate))
			.replace("{version}", ProxyService.encodeSegment(version))
			.replace("{prefix}", casedPrefix)
			.replace("{lowerprefix}", prefix)
			.replace("{sha256-checksum}", checksum);
	}
	
	/**
	 * Parses the lines of an index file, lines that are no json object are skipped.<br>
	 */
	@NonNull
	static List<ObjectNode> parseIndexFile(@NonNull String content) {
		List<ObjectNode> lines = new ArrayList<>();
		for (String line : content.split("\n")) {
			if (line.isBlank()) {
				continue;
			}
			try {
				if (Json.parse(line) instanceof ObjectNode node && Json.text(node, "vers") != null) {
					lines.add(node);
				}
			} catch (JacksonException ignored) {}
		}
		return lines;
	}
	
	/**
	 * Reads the configuration of the upstream of a remote registry.<br>
	 *
	 * @return The configuration, null if the upstream has none
	 */
	@Nullable
	private UpstreamConfig upstreamConfig(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote) throws Exception {
		URI uri = URI.create(remote.url() + "/config.json");
		RemoteContent.Document document = this.remoteContent.document(repository, remote, "config.json", uri, Map.of("Accept", "application/json"), MAX_DOCUMENT_SIZE);
		if (document == null) {
			return null;
		}
		ObjectNode config = Json.parseObject(document.content());
		String dl = Json.text(config, "dl");
		if (dl == null) {
			return null;
		}
		String api = Json.text(config, "api");
		try {
			// The templates are resolved against the configuration, a relative dl is relative to the index
			return new UpstreamConfig(dl.contains("{") ? dl : document.uri().resolve(dl).toString(), api == null ? null : document.uri().resolve(api).toString().replaceAll("/+$", ""));
		} catch (IllegalArgumentException e) {
			return null;
		}
	}
	
	/**
	 * Reads the index file of a crate from the upstream of a remote registry.<br>
	 */
	@Nullable
	private RemoteIndex remoteIndex(@NonNull RepositoryEntity repository, @NonNull String crate) throws Exception {
		RemoteConfigEntity remote = this.remoteConfig(repository);
		String path = indexPath(crate);
		URI uri = URI.create(remote.url() + "/" + path);
		RemoteContent.Document document = this.remoteContent.document(repository, remote, "index/" + path, uri, Map.of(), MAX_DOCUMENT_SIZE);
		if (document == null) {
			return null;
		}
		List<ObjectNode> lines = parseIndexFile(document.content());
		return lines.isEmpty() ? null : new RemoteIndex(remote, lines);
	}
	
	/**
	 * Serves a crate of a remote registry. Only a version the index of the upstream lists is fetched, from the {@code dl} template of the upstream,
	 * which may be another host ({@code index.crates.io} downloads from {@code static.crates.io}), and it has to match the checksum of the index.<br>
	 */
	private boolean serveRemoteCrate(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String crate, @NonNull String version) throws Exception {
		String path = cratePath(crate, version);
		FileEntity cached = this.services.artifacts().get(repository.id(), path);
		if (cached != null) {
			this.services.artifacts().serve(ctx, cached, "application/octet-stream");
			return true;
		}
		RemoteIndex index = this.remoteIndex(repository, crate);
		if (index == null) {
			return false;
		}
		for (ObjectNode line : index.lines()) {
			String checksum = Json.text(line, "cksum");
			if (!version.equals(Json.text(line, "vers")) || checksum == null) {
				continue;
			}
			UpstreamConfig config = this.upstreamConfig(repository, index.remote());
			if (config == null) {
				return false;
			}
			URI uri;
			try {
				uri = URI.create(downloadUrl(config.dl(), Json.text(line, "name", crate), version, checksum));
			} catch (IllegalArgumentException e) {
				return false;
			}
			ObjectNode metadata = line.deepCopy();
			metadata.put("yanked", false);
			RemoteContent.CachedVersion cachedVersion = new RemoteContent.CachedVersion(crate, version, Json.write(metadata), null);
			return this.remoteContent.serveArtifact(ctx, repository, index.remote(), path, uri, cachedVersion, Map.of("sha256", checksum));
		}
		return false;
	}
	
	/**
	 * Passes a search to the api of the upstream of a remote registry, the crates the caller may not read are removed from the result.<br>
	 *
	 * @return The result, null if the upstream has no api or did not answer
	 */
	@Nullable
	private ObjectNode remoteSearch(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull String query, int perPage) throws Exception {
		RemoteConfigEntity remote = this.remoteConfig(repository);
		UpstreamConfig config = this.upstreamConfig(repository, remote);
		if (config == null || config.api() == null) {
			return null;
		}
		URI uri;
		try {
			uri = URI.create(config.api() + "/api/v1/crates?q=" + java.net.URLEncoder.encode(query, java.nio.charset.StandardCharsets.UTF_8) + "&per_page=" + perPage);
		} catch (IllegalArgumentException e) {
			return null;
		}
		ObjectNode result;
		try (ProxyService.Response response = this.services.proxy().open(remote, uri, Map.of("Accept", "application/json"))) {
			if (response == null) {
				return null;
			}
			result = Json.parseObject(new String(response.body().readNBytes(MAX_DOCUMENT_SIZE), java.nio.charset.StandardCharsets.UTF_8));
		} catch (java.io.IOException e) {
			return null;
		}
		ArrayNode crates = Json.array();
		int removed = 0;
		for (JsonNode crate : result.path("crates")) {
			String name = Json.text(crate, "name");
			if (name != null && access.allows(AccessLevel.READ, name.toLowerCase(Locale.ROOT))) {
				crates.addObject().put("name", name).put("max_version", Json.text(crate, "max_version", "")).put("description", Json.text(crate, "description", ""));
			} else {
				removed++;
			}
		}
		ObjectNode root = Json.object();
		root.set("crates", crates);
		root.putObject("meta").put("total", Math.max(crates.size(), result.path("meta").path("total").asInt(crates.size()) - removed));
		return root;
	}
	
	/**
	 * Searches all members of a virtual registry the caller may read and merges the results in the order of the members, a crate found in several members
	 * is listed once with the result of the first.<br>
	 */
	@NonNull
	private ObjectNode virtualSearch(@NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, @NonNull String query, int perPage) throws Exception {
		Map<String, JsonNode> crates = new LinkedHashMap<>();
		int total = 0;
		for (RepositoryAccess member : this.members(repository, access.principal())) {
			ObjectNode result = this.classOf(member.repository()) == RepositoryClass.LOCAL ? this.localSearch(member.repository(), member, query, perPage) : this.remoteSearch(member.repository(), member, query, perPage);
			if (result == null) {
				continue;
			}
			total += result.path("meta").path("total").asInt(0);
			for (JsonNode crate : result.path("crates")) {
				String name = canonicalName(Json.text(crate, "name", ""));
				if (!access.allows(AccessLevel.READ, name) || crates.putIfAbsent(name, crate) != null) {
					total--;
				}
			}
		}
		ObjectNode root = Json.object();
		ArrayNode array = root.putArray("crates");
		crates.values().stream().limit(perPage).forEach(array::add);
		root.putObject("meta").put("total", Math.max(total, crates.size()));
		return root;
	}
	
	/**
	 * The download template and the api url of the configuration of an upstream.<br>
	 */
	private record UpstreamConfig(@NonNull String dl, @Nullable String api) {}
	
	/**
	 * The index file of a crate of an upstream.<br>
	 */
	private record RemoteIndex(@NonNull RemoteConfigEntity remote, @NonNull List<ObjectNode> lines) {}
	//endregion
	
	private void publish(@NonNull Context ctx, @NonNull RepositoryEntity repository) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.WRITE);
		this.services.bodies().withPackageBody(ctx, body -> {
			this.publish(ctx, repository, access, body);
			return null;
		});
	}
	
	private void publish(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryAccess access, byte @NonNull [] body) throws Exception {
		ByteBuffer buffer = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN);
		
		JsonNode payload;
		byte[] crate;
		try {
			// Validate each length against the bytes actually present before allocating, a crafted length prefix
			// would otherwise trigger a multi gigabyte allocation (OutOfMemoryError) from a tiny request body.
			int jsonLength = buffer.getInt();
			if (jsonLength < 0 || jsonLength > buffer.remaining()) {
				throw cargoError(400, "Invalid publish request body");
			}
			byte[] json = new byte[jsonLength];
			buffer.get(json);
			payload = Json.parse(json);
			int crateLength = buffer.getInt();
			if (crateLength < 0 || crateLength > buffer.remaining()) {
				throw cargoError(400, "Invalid publish request body");
			}
			crate = new byte[crateLength];
			buffer.get(crate);
		} catch (java.nio.BufferUnderflowException | NegativeArraySizeException | JacksonException e) {
			throw cargoError(400, "Invalid publish request body");
		}
		
		this.checkPublish(access, payload);
		StoredBlob blob = this.services.artifacts().upload(crate);
		this.publish(access, payload, blob);
		
		ObjectNode root = Json.object();
		ObjectNode warnings = root.putObject("warnings");
		warnings.putArray("invalid_categories");
		warnings.putArray("invalid_badges");
		warnings.putArray("other");
		json(ctx, 200, root);
	}
	
	/**
	 * Checks the metadata of a publish against the rules of the registry: a valid name and version, the level on the crate,
	 * no other crate whose name only differs in {@code -} and {@code _} and no version that only differs in its build metadata.<br>
	 */
	private void checkPublish(@NonNull RepositoryAccess access, @NonNull JsonNode payload) throws Exception {
		RepositoryEntity repository = access.repository();
		String name = Json.text(payload, "name");
		String version = Json.text(payload, "vers");
		if (name == null || !CRATE_NAME.matcher(name).matches()) {
			throw cargoError(400, "Invalid crate name: " + name);
		}
		if (version == null || !CRATE_VERSION.matcher(version).matches()) {
			throw cargoError(400, "Invalid crate version: " + version);
		}
		String key = name.toLowerCase(Locale.ROOT);
		if (!access.allows(AccessLevel.WRITE, key)) {
			throw cargoError(403, "not permitted to publish crate `" + name + "` to repository " + repository.name());
		}
		// Cargo treats '-' and '_' in crate names as equal, so foo-bar and foo_bar must not become two crates
		for (String other : this.services.packages().packageNames(repository.id())) {
			if (!other.equals(key) && canonicalName(other).equals(canonicalName(key))) {
				throw cargoError(400, "crate `" + name + "` conflicts with the existing crate `" + other + "`");
			}
		}
		List<PackageVersionEntity> existing = this.services.packages().versions(repository.id(), key);
		for (PackageVersionEntity entity : existing) {
			if (stripBuild(entity.version()).equals(stripBuild(version))) {
				throw cargoError(409, "crate version `" + version + "` is already uploaded");
			}
		}
		if (!existing.isEmpty()) {
			String existingName = Json.text(Json.parseObject(existing.getFirst().metadata()), "name", name);
			if (!existingName.equals(name)) {
				throw cargoError(400, "crate was previously named `" + existingName + "`");
			}
		}
	}
	
	/**
	 * Records a published crate with its index line.<br>
	 */
	private Upload.@NonNull Result publish(@NonNull RepositoryAccess access, @NonNull JsonNode payload, @NonNull StoredBlob blob) throws Exception {
		RepositoryEntity repository = access.repository();
		Principal principal = access.principal();
		String name = Objects.requireNonNull(Json.text(payload, "name"));
		String version = Objects.requireNonNull(Json.text(payload, "vers"));
		String key = name.toLowerCase(Locale.ROOT);
		ObjectNode line = indexLine(payload, name, version, blob.sha256());
		try {
			this.services.artifacts().transaction(work -> {
				this.services.artifacts().put(work, repository.id(), cratePath(key, version), blob, "application/octet-stream", key, version, null, username(principal));
				return this.services.packages().create(work, repository.id(), key, version, Json.write(line), username(principal));
			});
		} catch (SqlException e) {
			if (SqlErrors.isUniqueViolation(e)) {
				throw cargoError(409, "crate version `" + version + "` is already uploaded");
			}
			throw e;
		}
		return new Upload.Result(key, version, List.of(cratePath(key, version)), true);
	}
	
	/**
	 * Builds the metadata {@code cargo publish} sends from the normalized {@code Cargo.toml} that {@code cargo package} writes into a crate.<br>
	 * <p>
	 *     The dependencies of {@code [dependencies]}, {@code [dev-dependencies]}, {@code [build-dependencies]} and of their {@code [target.*]} variants are listed
	 *     with their requirement, features, optional and default features flags and a rename. A dependency without version (a path dependency) is left out,
	 *     {@code cargo package} removes those of a publishable crate, and the {@code registry-index} of a dependency of another registry is kept.
	 * </p>
	 */
	@NonNull
	static ObjectNode payloadOf(@NonNull ObjectNode manifest) {
		JsonNode pkg = manifest.path("package");
		ObjectNode payload = Json.object();
		payload.put("name", Json.text(pkg, "name"));
		payload.put("vers", Json.text(pkg, "version"));
		ArrayNode deps = payload.putArray("deps");
		addDependencies(deps, manifest, null);
		for (Map.Entry<String, JsonNode> target : manifest.path("target").properties()) {
			addDependencies(deps, target.getValue(), target.getKey());
		}
		payload.set("features", manifest.path("features").isObject() ? manifest.get("features") : Json.object());
		for (String[] field : new String[][] { { "links", "links" }, { "rust-version", "rust_version" }, { "description", "description" }, { "license", "license" },
			{ "repository", "repository" }, { "homepage", "homepage" }, { "documentation", "documentation" } }) {
			String value = Json.text(pkg, field[0]);
			if (value != null) {
				payload.put(field[1], value);
			}
		}
		return payload;
	}
	
	private static void addDependencies(@NonNull ArrayNode deps, @NonNull JsonNode table, @Nullable String target) {
		for (String[] section : new String[][] { { "dependencies", "normal" }, { "dev-dependencies", "dev" }, { "dev_dependencies", "dev" }, { "build-dependencies", "build" }, { "build_dependencies", "build" } }) {
			for (Map.Entry<String, JsonNode> entry : table.path(section[0]).properties()) {
				JsonNode value = entry.getValue();
				String requirement = value.isString() ? value.asString() : Json.text(value, "version");
				if (requirement == null) {
					continue;
				}
				ObjectNode dep = deps.addObject();
				String renamed = value.isObject() ? Json.text(value, "package") : null;
				dep.put("name", renamed != null ? renamed : entry.getKey());
				if (renamed != null) {
					dep.put("explicit_name_in_toml", entry.getKey());
				}
				dep.put("version_req", requirement);
				dep.set("features", value.path("features").isArray() ? value.get("features") : Json.array());
				dep.put("optional", value.path("optional").asBoolean(false));
				JsonNode defaults = value.has("default-features") ? value.get("default-features") : value.path("default_features");
				dep.put("default_features", defaults.isBoolean() ? defaults.asBoolean() : true);
				if (target != null) {
					dep.put("target", target);
				}
				dep.put("kind", section[1]);
				String registry = Json.text(value, "registry-index");
				if (registry != null) {
					dep.put("registry", registry);
				}
			}
		}
	}
	
	/**
	 * Publishes a {@code .crate} of the web ui like {@code cargo publish}, the metadata is read from the {@code Cargo.toml} of the crate.<br>
	 */
	@Override
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		Upload.Part file = upload.requireFile("file");
		if (!file.fileName().toLowerCase(Locale.ROOT).endsWith(".crate")) {
			throw HttpError.badRequest(file.fileName() + " is not a crate (.crate), build it with cargo package");
		}
		Map<String, byte[]> entries;
		try {
			entries = this.services.artifacts().blobStore().withLocalFile(file.blob().sha256(), path -> PackageArchive.tar(path, name -> PackageArchive.depth(name) == 1 && name.endsWith("/Cargo.toml"), MAX_DOCUMENT_SIZE));
		} catch (java.io.IOException e) {
			throw HttpError.badRequest(file.fileName() + " is not a readable crate: " + e.getMessage());
		}
		if (entries.isEmpty()) {
			throw HttpError.badRequest(file.fileName() + " contains no Cargo.toml");
		}
		ObjectNode manifest;
		try {
			manifest = net.luis.artifactory.util.Toml.parse(new String(entries.values().iterator().next(), java.nio.charset.StandardCharsets.UTF_8));
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest("The Cargo.toml of " + file.fileName() + " is not valid: " + e.getMessage());
		}
		ObjectNode payload = payloadOf(manifest);
		try {
			this.checkPublish(upload.access(), payload);
		} catch (HttpError e) {
			FileEntity existing = this.services.artifacts().get(upload.repository().id(), cratePath(Objects.requireNonNullElse(Json.text(payload, "name"), "").toLowerCase(Locale.ROOT), Objects.requireNonNullElse(Json.text(payload, "vers"), "")));
			if (e.status() == 409 && existing != null && existing.sha256().equals(file.blob().sha256())) {
				return new Upload.Result(existing.packageName(), existing.version(), List.of(existing.path()), false);
			}
			throw HttpError.of(e.status(), e.getMessage());
		}
		try {
			return this.publish(upload.access(), payload, file.blob());
		} catch (HttpError e) {
			throw HttpError.of(e.status(), e.getMessage());
		}
	}
	
	/**
	 * Applies the rules of a publish to a promoted crate: no crate of the target whose name only differs in {@code -} and {@code _}
	 * and no version of it that only differs in the build metadata.<br>
	 */
	@Override
	protected void checkPromotion(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		String target = promotion.target().repository().id();
		String key = Objects.requireNonNull(plan.packageName());
		String version = Objects.requireNonNull(plan.version());
		for (String other : this.services.packages().packageNames(target)) {
			if (!other.equals(key) && canonicalName(other).equals(canonicalName(key))) {
				throw HttpError.conflict("crate `" + key + "` conflicts with the crate `" + other + "` of repository " + promotion.target().repository().name());
			}
		}
		for (PackageVersionEntity entity : this.services.packages().versions(work, target, key)) {
			if (!entity.version().equals(version) && stripBuild(entity.version()).equals(stripBuild(version))) {
				throw HttpError.conflict("crate version `" + version + "` conflicts with the version `" + entity.version() + "` of repository " + promotion.target().repository().name());
			}
		}
	}
	
	/**
	 * Promotes a crate with its index line. The dependencies of a cached crate name no registry when they come from the upstream itself,
	 * in the target they would resolve against the target, so they get the registry of the upstream.<br>
	 */
	@Override
	protected @NonNull PromotedVersion planPromotion(@NonNull Promotion promotion, @NonNull String packageName, @NonNull String version) throws Exception {
		PromotedVersion plan = super.planPromotion(promotion, packageName, version);
		if (promotion.sourceKind() != RepositoryClass.REMOTE || plan.metadata() == null) {
			return plan;
		}
		RemoteConfigEntity remote = this.services.repositories().remoteConfig(promotion.source().repository().id());
		if (remote == null) {
			return plan;
		}
		String url = remote.url();
		String registry = url.contains("index.crates.io") || url.contains("github.com/rust-lang/crates.io-index") ? CRATES_IO_INDEX : "sparse+" + (url.endsWith("/") ? url : url + "/");
		ObjectNode line = Json.parseObject(plan.metadata());
		for (JsonNode dep : line.path("deps")) {
			if (dep instanceof ObjectNode node && Json.text(node, "registry") == null) {
				node.put("registry", registry);
			}
		}
		return plan.withMetadata(Json.write(line));
	}
	
	private void yank(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String crate, @NonNull String version, boolean yanked) throws Exception {
		this.authorize(ctx, repository, AccessLevel.WRITE, crate);
		if (!this.services.packages().setYanked(repository.id(), crate, version, yanked)) {
			throw cargoError(404, "No such package or version");
		}
		ObjectNode root = Json.object();
		root.put("ok", true);
		json(ctx, 200, root);
	}
	
	private void owners(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String crate, @NonNull String method) throws Exception {
		this.authorize(ctx, repository, "GET".equals(method) ? AccessLevel.READ : AccessLevel.WRITE, crate);
		List<PackageVersionEntity> versions = this.services.packages().versions(repository.id(), crate);
		if (versions.isEmpty()) {
			throw cargoError(404, "No such package");
		}
		ObjectNode root = Json.object();
		if ("GET".equals(method)) {
			ArrayNode users = root.putArray("users");
			Set<String> owners = new TreeSet<>();
			versions.stream().map(PackageVersionEntity::createdBy).filter(Objects::nonNull).forEach(owners::add);
			int id = 1;
			for (String owner : owners) {
				users.addObject().put("id", id++).put("login", owner).put("name", owner);
			}
		} else {
			root.put("ok", true);
			root.put("msg", "owners are managed with repository permissions");
		}
		json(ctx, 200, root);
	}
}
