package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.handler.format.GoModule.InvalidModuleException;
import net.luis.artifactory.handler.format.GoModule.ModuleZip;
import net.luis.artifactory.http.BodyReader;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.ProxyService;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.Versions;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Go module proxy implementing the {@code GOPROXY} protocol.<br>
 * <ul>
 *     <li>Proxy url: {@code GOPROXY={base}/go/{repo}}</li>
 *     <li>Endpoints: {@code {module}/@v/list}, {@code {module}/@v/{version}.info}, {@code .mod}, {@code .zip} and {@code {module}/@latest},
 *     module paths and versions escaped with {@code !} for every upper case letter</li>
 *     <li>Upload: {@code PUT {base}/go/{repo}/{module}/@v/{version}.zip}, the zip as body or as {@code multipart/form-data} with the parts {@code zip},
 *     {@code mod} and {@code info}</li>
 *     <li>Delete: {@code DELETE {base}/go/{repo}/{module}/@v/{version}}</li>
 *     <li>Checksum database proxy of a remote repository: {@code sumdb/{name}/...}</li>
 * </ul>
 * <p>
 *     The package of a version is the module path and the version the module version. A version is stored as its zip, its {@code go.mod}
 *     and its {@code .info} at {@code {module}/@v/{version}.{zip,mod,info}}, unescaped, so the files have the names users know.
 *     Only the zip counts as a download, because the go command fetches the {@code go.mod} of every module of the module graph, also of those it never builds.
 * </p>
 * <p>
 *     The go command treats {@code 404} and {@code 410} as "not found" and then asks the next proxy of {@code GOPROXY}, any other error stops the resolution.
 *     A remote repository therefore passes these answers of its upstream on and answers {@code 502} if the upstream does not answer,
 *     so an outage never makes the go command fall back to another source silently.
 * </p>
 */
public class GoHandler extends FormatHandler {

	public static final String ZIP_TYPE = "application/zip";
	public static final String MOD_TYPE = "text/plain; charset=utf-8";
	public static final String INFO_TYPE = "application/json";
	private static final int MAX_DOCUMENT_SIZE = 4 * 1024 * 1024;
	private static final Pattern SUMDB_NAME = Pattern.compile("[a-z0-9][a-z0-9.-]{0,252}");
	private static final Pattern SUMDB_PATH = Pattern.compile("[A-Za-z0-9._~!@+/-]{1,1024}");

	public GoHandler(@NonNull Services services) {
		super(services);
	}

	/**
	 * The path a file of a version is stored at.<br>
	 *
	 * @param extension {@code zip}, {@code mod} or {@code info}
	 */
	@NonNull
	static String filePath(@NonNull String module, @NonNull String version, @NonNull String extension) {
		return module + "/@v/" + version + "." + extension;
	}

	@NonNull
	private static String contentType(@NonNull String extension) {
		return switch (extension) {
			case "zip" -> ZIP_TYPE;
			case "mod" -> MOD_TYPE;
			default -> INFO_TYPE;
		};
	}

	/**
	 * Parses the path of a request below the repository.<br>
	 *
	 * @param path The decoded path, module path and version still escaped
	 * @return The request, null if the path is no endpoint of the protocol or is not escaped correctly
	 */
	@Nullable
	static Target parse(@NonNull String path) {
		if (path.endsWith("/@latest")) {
			String module = GoModule.unescape(path.substring(0, path.length() - "/@latest".length()));
			return module == null || module.isEmpty() ? null : new Target(module, Endpoint.LATEST, null);
		}
		int at = path.lastIndexOf("/@v/");
		if (at <= 0) {
			return null;
		}
		String module = GoModule.unescape(path.substring(0, at));
		String rest = path.substring(at + "/@v/".length());
		if (module == null || rest.isEmpty() || rest.contains("/")) {
			return null;
		}
		if (rest.equals("list")) {
			return new Target(module, Endpoint.LIST, null);
		}
		Endpoint endpoint = Endpoint.VERSION;
		for (Endpoint candidate : List.of(Endpoint.INFO, Endpoint.MOD, Endpoint.ZIP)) {
			if (rest.endsWith("." + candidate.extension())) {
				endpoint = candidate;
				rest = rest.substring(0, rest.length() - candidate.extension().length() - 1);
				break;
			}
		}
		String version = GoModule.unescape(rest);
		return version == null || version.isEmpty() ? null : new Target(module, endpoint, version);
	}

	/**
	 * Parses a version list, the first field of every line that is a canonical version, as the go command reads it.<br>
	 */
	@NonNull
	static List<String> parseList(@NonNull String content) {
		List<String> versions = new ArrayList<>();
		for (String line : content.split("\n")) {
			String[] fields = line.strip().split("\\s+");
			if (!fields[0].isEmpty() && GoModule.isCanonicalVersion(fields[0]) && !versions.contains(fields[0])) {
				versions.add(fields[0]);
			}
		}
		return versions;
	}

	/**
	 * Checks the json of an {@code .info} or {@code @latest} answer of an upstream.<br>
	 *
	 * @return The version it names
	 * @throws IllegalArgumentException If it is no json object with a canonical {@code Version}
	 */
	@NonNull
	static String infoVersion(@NonNull String content) {
		JsonNode node;
		try {
			node = Json.parse(content);
		} catch (JacksonException e) {
			throw new IllegalArgumentException("not json: " + e.getOriginalMessage());
		}
		String version = node instanceof ObjectNode object ? Json.text(object, "Version") : null;
		if (version == null || !GoModule.isCanonicalVersion(version)) {
			throw new IllegalArgumentException("no canonical Version");
		}
		return version;
	}

	@NonNull
	private static HttpError status(int status, @NonNull String what) {
		return switch (status) {
			case 404, 410 -> HttpError.of(status, "not found: " + what);
			default -> HttpError.of(502, "The upstream did not answer for " + what);
		};
	}

	@Override
	public @NonNull RepositoryType type() {
		return RepositoryType.GO;
	}

	@Override
	public void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		String method = Requests.method(ctx);
		boolean read = "GET".equals(method) || "HEAD".equals(method);
		RepositoryClass kind = this.classOf(repository);
		if (kind != RepositoryClass.LOCAL && !read) {
			this.authorizeAny(ctx, repository, AccessLevel.READ);
			throw readOnly();
		}
		String path = Requests.decode(rawPath);
		if (path.startsWith("sumdb/")) {
			if (!read) {
				throw HttpError.methodNotAllowed();
			}
			this.sumdb(ctx, repository, kind, path.substring("sumdb/".length()));
			return;
		}
		Target target = parse(path);
		if (target == null) {
			throw HttpError.notFound();
		}
		if ("PUT".equals(method) && target.endpoint() == Endpoint.ZIP) {
			this.upload(ctx, repository, target.module(), Objects.requireNonNull(target.version()));
			return;
		}
		if ("DELETE".equals(method) && target.version() != null) {
			this.delete(ctx, repository, target.module(), target.version());
			return;
		}
		if (!read || target.endpoint() == Endpoint.VERSION) {
			throw HttpError.methodNotAllowed();
		}
		// The go command only tries the next proxy of GOPROXY after a 404 or 410, a module the caller may not read is answered like a missing one
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
		access.requireFound(AccessLevel.READ, target.module(), () -> status(404, target.module()));
		Principal principal = access.principal();
		switch (target.endpoint()) {
			case LIST -> {
				Listing listing = this.list(repository, kind, principal, target.module());
				if (listing.versions() == null) {
					throw status(listing.status(), target.module());
				}
				StringBuilder body = new StringBuilder();
				listing.versions().stream().sorted(Versions.GO).forEach(version -> body.append(version).append('\n'));
				// The list changes with every publish, a client has to ask again
				ctx.header("Cache-Control", "no-cache");
				text(ctx, 200, body.toString());
			}
			case LATEST -> {
				Answer latest = this.latest(repository, kind, principal, target.module());
				if (latest.content() == null) {
					throw status(latest.status(), target.module() + "@latest");
				}
				ctx.header("Cache-Control", "no-cache");
				ctx.status(200).contentType(INFO_TYPE).result(latest.content());
			}
			default -> {
				String version = Objects.requireNonNull(target.version());
				int status = this.serveFile(ctx, repository, kind, principal, target.module(), version, target.endpoint().extension());
				if (status != 200) {
					throw status(status, target.module() + "@" + version);
				}
			}
		}
	}

	//region Reading

	/**
	 * Returns the versions of a module without pseudo-versions, as the {@code list} endpoint lists them:
	 * the stored versions of a local repository, the list of the upstream of a remote repository and the union of all members of a virtual repository.<br>
	 */
	@NonNull
	private Listing list(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String module) throws Exception {
		switch (kind) {
			case LOCAL -> {
				List<PackageVersionEntity> versions = this.services.packages().versions(repository.id(), module);
				if (versions.isEmpty()) {
					return new Listing(null, 404);
				}
				return new Listing(versions.stream().map(PackageVersionEntity::version).filter(version -> !GoModule.isPseudoVersion(version)).toList(), 200);
			}
			case REMOTE -> {
				RemoteConfigEntity remote = this.remoteConfig(repository);
				RemoteContent.Lookup lookup = this.remoteContent.lookup(repository, remote, "list/" + module, this.upstream(remote, module, "@v/list"), Map.of(), MAX_DOCUMENT_SIZE, null);
				if (lookup.document() == null) {
					return new Listing(null, lookup.missing() != 0 ? lookup.missing() : 502);
				}
				return new Listing(parseList(lookup.document().content()).stream().filter(version -> !GoModule.isPseudoVersion(version)).toList(), 200);
			}
			case VIRTUAL -> {
				Set<String> versions = new LinkedHashSet<>();
				boolean found = false;
				boolean unavailable = false;
				for (RepositoryAccess member : this.members(repository, principal, module)) {
					Listing listing = this.list(member.repository(), this.classOf(member.repository()), principal, module);
					if (listing.versions() != null) {
						found = true;
						versions.addAll(listing.versions());
					} else if (listing.status() == 502) {
						unavailable = true;
					}
				}
				if (found) {
					return new Listing(List.copyOf(versions), 200);
				}
				return new Listing(null, unavailable ? 502 : 404);
			}
		}
		return new Listing(null, 404);
	}

	/**
	 * Returns the {@code .info} of the latest version of a module: of the stored versions of a local repository as the go command selects it from a list,
	 * the {@code @latest} of the upstream of a remote repository, and for a virtual repository the latest of the versions its members select,
	 * where the first member that selects a version wins.<br>
	 */
	@NonNull
	private Answer latest(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String module) throws Exception {
		switch (kind) {
			case LOCAL -> {
				Map<String, String> infos = new HashMap<>();
				for (PackageVersionEntity version : this.services.packages().versions(repository.id(), module)) {
					infos.put(version.version(), version.metadata());
				}
				String latest = GoModule.latest(infos.keySet());
				return latest == null ? new Answer(null, 404) : new Answer(infos.get(latest), 200);
			}
			case REMOTE -> {
				RemoteConfigEntity remote = this.remoteConfig(repository);
				RemoteContent.Lookup lookup = this.remoteContent.lookup(repository, remote, "latest/" + module, this.upstream(remote, module, "@latest"), Map.of(), MAX_DOCUMENT_SIZE, GoHandler::infoVersion);
				if (lookup.document() == null) {
					return new Answer(null, lookup.missing() != 0 ? lookup.missing() : 502);
				}
				return new Answer(lookup.document().content(), 200);
			}
			case VIRTUAL -> {
				Map<String, String> infos = new LinkedHashMap<>();
				boolean unavailable = false;
				for (RepositoryAccess member : this.members(repository, principal, module)) {
					Answer answer = this.latest(member.repository(), this.classOf(member.repository()), principal, module);
					if (answer.content() != null) {
						infos.putIfAbsent(infoVersion(answer.content()), answer.content());
					} else if (answer.status() == 502) {
						unavailable = true;
					}
				}
				String latest = GoModule.latest(infos.keySet());
				if (latest != null) {
					return new Answer(infos.get(latest), 200);
				}
				return new Answer(null, unavailable ? 502 : 404);
			}
		}
		return new Answer(null, 404);
	}

	/**
	 * Serves the {@code .info}, {@code .mod} or {@code .zip} of a version: the stored file of a local repository, the cached or upstream file of a remote repository,
	 * or the file of the first member of a virtual repository that has the version.<br>
	 * A remote repository caches the files of a canonical version, they never change, and passes the {@code .info} of a query such as a branch name
	 * through as a metadata document, because the upstream resolves it again once it changed.<br>
	 *
	 * @return 200 if the request was served, 404 or 410 if the version does not exist, 502 if an upstream did not answer
	 */
	private int serveFile(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String module,
						  @NonNull String version, @NonNull String extension) throws Exception {
		switch (kind) {
			case LOCAL -> {
				FileEntity file = this.services.artifacts().get(repository.id(), filePath(module, version, extension));
				if (file == null) {
					return 404;
				}
				this.services.artifacts().serve(ctx, file, contentType(extension), "zip".equals(extension));
				return 200;
			}
			case REMOTE -> {
				RemoteConfigEntity remote = this.remoteConfig(repository);
				URI uri = this.upstream(remote, module, "@v/" + GoModule.escape(version) + "." + extension);
				if (!GoModule.isCanonicalVersion(version)) {
					if (!"info".equals(extension)) {
						return 404;
					}
					RemoteContent.Lookup lookup = this.remoteContent.lookup(repository, remote, "info/" + module + "@" + version, uri, Map.of(), MAX_DOCUMENT_SIZE, GoHandler::infoVersion);
					if (lookup.document() == null) {
						return lookup.missing() != 0 ? lookup.missing() : 502;
					}
					ctx.status(200).contentType(INFO_TYPE).result(lookup.document().content());
					return 200;
				}
				ObjectNode metadata = Json.object();
				metadata.put("Version", version);
				RemoteContent.CachedVersion cached = new RemoteContent.CachedVersion(module, version, Json.write(metadata), null);
				return this.remoteContent.serveArtifactWithStatus(ctx, repository, remote, filePath(module, version, extension), uri, cached, contentType(extension), "zip".equals(extension));
			}
			case VIRTUAL -> {
				boolean unavailable = false;
				for (RepositoryAccess member : this.members(repository, principal, module)) {
					int status = this.serveFile(ctx, member.repository(), this.classOf(member.repository()), principal, module, version, extension);
					if (status == 200) {
						return 200;
					}
					unavailable |= status == 502;
				}
				return unavailable ? 502 : 404;
			}
		}
		return 404;
	}

	/**
	 * The upstream url of an endpoint of a module, the module path is escaped as the protocol requires.<br>
	 */
	@NonNull
	private URI upstream(@NonNull RemoteConfigEntity remote, @NonNull String module, @NonNull String endpoint) {
		try {
			return URI.create(remote.url().replaceAll("/+$", "") + "/" + GoModule.escape(module) + "/" + endpoint);
		} catch (IllegalArgumentException e) {
			throw HttpError.of(502, "Invalid upstream url of " + this.services.repositories().reference(remote.repository()));
		}
	}

	/**
	 * Proxies the checksum database ({@code GOSUMDB}) through the upstream of a remote repository, a virtual repository through its first remote member.<br>
	 * The go command asks {@code sumdb/{name}/supported} first and connects to the checksum database directly if the proxy answers {@code 404} or {@code 410},
	 * which a local repository and an upstream without the endpoint therefore answer.<br>
	 * The answers are passed through and not cached, the go command verifies the signed tree heads and tiles itself.<br>
	 */
	private void sumdb(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @NonNull String path) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
		int slash = path.indexOf('/');
		String name = slash < 0 ? path : path.substring(0, slash);
		String rest = slash < 0 ? "" : path.substring(slash + 1);
		if (!SUMDB_NAME.matcher(name).matches() || !SUMDB_PATH.matcher(rest).matches() || Arrays.asList(rest.split("/")).contains("..")) {
			throw HttpError.notFound();
		}
		RepositoryEntity target = switch (kind) {
			case LOCAL -> null;
			case REMOTE -> repository;
			case VIRTUAL -> {
				RepositoryEntity first = null;
				for (RepositoryAccess member : this.members(repository, access.principal())) {
					if (this.classOf(member.repository()) == RepositoryClass.REMOTE) {
						first = member.repository();
						break;
					}
				}
				yield first;
			}
		};
		if (target == null) {
			throw HttpError.notFound("This repository does not proxy checksum databases");
		}
		RemoteConfigEntity remote = this.remoteConfig(target);
		URI uri;
		try {
			uri = URI.create(remote.url().replaceAll("/+$", "") + "/sumdb/" + name + "/" + rest);
		} catch (IllegalArgumentException e) {
			throw HttpError.notFound();
		}
		ProxyService.Response response = this.services.proxy().send(remote, "GET", uri, Map.of(), null);
		if ("supported".equals(rest)) {
			if (response != null) {
				response.closeQuietly();
			}
			if (response == null || response.status() != 200) {
				throw HttpError.notFound("The upstream does not proxy the checksum database " + name);
			}
			text(ctx, 200, "");
			return;
		}
		if (response == null || response.status() != 200) {
			if (response != null) {
				response.closeQuietly();
			}
			throw status(response == null ? 502 : response.status(), "sumdb/" + name + "/" + rest);
		}
		this.remoteContent.pass(ctx, response, null, "text/plain; charset=utf-8");
	}
	//endregion

	//region Publishing

	/**
	 * Publishes a version from its zip, sent as body or as the part {@code zip} of a {@code multipart/form-data} body with the optional parts {@code mod} and {@code info}.<br>
	 * The {@code go.mod} is taken from the zip, a module without one gets the {@code go.mod} the go command synthesizes, or an uploaded {@code mod}.
	 * The {@code .info} gets the upload time unless an uploaded {@code info} names a {@code Time}, for example the time of the commit.<br>
	 * A version is never replaced, uploading the identical zip again is answered with {@code 200} and changes nothing.<br>
	 */
	private void upload(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String module, @NonNull String version) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.WRITE, module);
		try {
			GoModule.checkModulePath(module);
		} catch (InvalidModuleException e) {
			throw HttpError.badRequest(e.getMessage());
		}
		if (!GoModule.isCanonicalVersion(version)) {
			throw HttpError.badRequest("Version " + version + " is not a canonical semantic version such as v1.2.3, v1.2.3-rc.1 or a pseudo-version");
		}
		long length = ctx.req().getContentLengthLong();
		if (length > GoModule.MAX_ZIP_SIZE + (ctx.isMultipartFormData() ? GoModule.MAX_GO_MOD_SIZE + BodyReader.MAX_JSON_BODY : 0)) {
			throw HttpError.payloadTooLarge();
		}
		this.services.artifacts().requireQuota(repository.id(), null, length);

		byte[] uploadedMod = null;
		byte[] uploadedInfo = null;
		StoredBlob zipBlob;
		if (ctx.isMultipartFormData()) {
			UploadedFile zip = ctx.uploadedFile("zip");
			if (zip == null) {
				throw HttpError.badRequest("Missing part zip");
			}
			uploadedMod = part(ctx, "mod", GoModule.MAX_GO_MOD_SIZE);
			uploadedInfo = part(ctx, "info", BodyReader.MAX_JSON_BODY);
			try (InputStream input = zip.content()) {
				zipBlob = this.services.artifacts().upload(input);
			}
		} else {
			try (InputStream input = ctx.bodyInputStream()) {
				zipBlob = this.services.artifacts().upload(input);
			}
		}

		Published published = this.publish(repository, module, version, zipBlob, uploadedMod, uploadedInfo, username(principal));
		ObjectNode response = Json.object();
		response.put("module", module);
		response.put("version", version);
		response.put("path", filePath(module, version, "zip"));
		response.set("info", published.info());
		json(ctx, published.stored() ? 201 : 200, response);
	}
	
	/**
	 * Publishes a version from its stored zip, checked like the go command checks a downloaded module, the blobs are released if it is rejected.<br>
	 *
	 * @param uploadedMod The uploaded {@code go.mod}, null to take it from the zip
	 * @param uploadedInfo The uploaded {@code .info}, null for one with the time of the upload
	 */
	@NonNull
	private Published publish(@NonNull RepositoryEntity repository, @NonNull String module, @NonNull String version, @NonNull StoredBlob zipBlob, byte @Nullable [] uploadedMod,
							  byte @Nullable [] uploadedInfo, @Nullable String createdBy) throws Exception {
		List<StoredBlob> blobs = new ArrayList<>(List.of(zipBlob));
		try {
			ModuleZip zip = this.services.artifacts().blobStore().withLocalFile(zipBlob.sha256(), path -> GoModule.readZip(path, module, version));
			GoModule.checkPathMajor(module, version, zip.goMod() != null);
			byte[] mod = goMod(module, zip, uploadedMod);
			ObjectNode info = info(version, uploadedInfo);
			StoredBlob modBlob = this.services.artifacts().upload(mod);
			StoredBlob infoBlob = this.services.artifacts().upload(Json.write(info).getBytes(StandardCharsets.UTF_8));
			blobs.add(modBlob);
			blobs.add(infoBlob);
			
			boolean stored = this.store(repository, module, version, zipBlob, modBlob, infoBlob, Json.write(info), createdBy);
			if (!stored) {
				this.release(repository, blobs);
			}
			return new Published(stored, stored ? info : Json.parseObject(Objects.requireNonNull(this.services.packages().get(repository.id(), module, version)).metadata()));
		} catch (InvalidModuleException e) {
			this.release(repository, blobs);
			throw HttpError.badRequest(e.getMessage());
		} catch (HttpError | SqlException | IOException e) {
			this.release(repository, blobs);
			throw e;
		}
	}
	
	/**
	 * Publishes a module zip of the web ui like {@code PUT {module}/@v/{version}.zip}, with the module path and the version of the fields
	 * {@code module} and {@code version} and the optional files {@code mod} and {@code info}.<br>
	 */
	@Override
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		RepositoryEntity repository = upload.repository();
		String module = upload.requireField("module");
		String version = upload.requireField("version");
		if (!upload.access().allows(AccessLevel.WRITE, module)) {
			throw upload.access().forbidden(AccessLevel.WRITE, module);
		}
		try {
			GoModule.checkModulePath(module);
		} catch (InvalidModuleException e) {
			throw HttpError.badRequest(e.getMessage());
		}
		if (!GoModule.isCanonicalVersion(version)) {
			throw HttpError.badRequest("Version " + version + " is not a canonical semantic version such as v1.2.3, v1.2.3-rc.1 or a pseudo-version");
		}
		Upload.Part zip = upload.requireFile("zip");
		if (zip.blob().size() > GoModule.MAX_ZIP_SIZE) {
			throw HttpError.payloadTooLarge();
		}
		byte[] mod = this.optionalPart(upload, "mod", GoModule.MAX_GO_MOD_SIZE);
		byte[] info = this.optionalPart(upload, "info", BodyReader.MAX_JSON_BODY);
		Published published = this.publish(repository, module, version, zip.blob(), mod, info, upload.username());
		return new Upload.Result(module, version, List.of(filePath(module, version, "zip"), filePath(module, version, "mod"), filePath(module, version, "info")), published.stored());
	}
	
	private byte @Nullable [] optionalPart(@NonNull Upload upload, @NonNull String name, long max) throws IOException {
		Upload.Part part = upload.file(name);
		if (part == null) {
			String value = upload.field(name);
			return value == null ? null : value.getBytes(StandardCharsets.UTF_8);
		}
		if (part.blob().size() > max) {
			throw HttpError.badRequest("Part " + name + " is larger than " + max + " bytes");
		}
		byte[] data = this.services.artifacts().blobStore().read(part.blob().sha256());
		return data.length == 0 ? null : data;
	}
	
	/**
	 * Promotes a version with its zip, {@code go.mod} and {@code .info}. A remote repository caches the files of a version one by one,
	 * the go command fetches the {@code go.mod} of every module of the module graph but the zip only of those it builds,
	 * so a cached version needs its zip, and a missing {@code go.mod} or {@code .info} is created from the zip like for an upload.<br>
	 */
	@Override
	protected @NonNull PromotedVersion planPromotion(@NonNull Promotion promotion, @NonNull String packageName, @NonNull String version) throws Exception {
		PromotedVersion plan = super.planPromotion(promotion, packageName, version);
		Map<String, PromotedFile> files = new LinkedHashMap<>();
		plan.files().forEach(file -> files.put(file.path(), file));
		PromotedFile zip = files.get(filePath(packageName, version, "zip"));
		if (zip == null) {
			throw HttpError.conflict("The zip of " + packageName + " " + version + " is not stored in repository " + promotion.source().repository().name()
				+ (promotion.sourceKind() == RepositoryClass.REMOTE ? ", it is cached once the go command downloaded it through the repository" : ""));
		}
		String metadata = plan.metadata();
		if (!files.containsKey(filePath(packageName, version, "mod"))) {
			byte[] mod;
			try {
				ModuleZip module = this.services.artifacts().blobStore().withLocalFile(zip.blob().sha256(), path -> GoModule.readZip(path, packageName, version));
				mod = goMod(packageName, module, null);
			} catch (InvalidModuleException e) {
				throw HttpError.conflict("The zip of " + packageName + " " + version + " is not a valid module: " + e.getMessage());
			}
			StoredBlob blob = this.services.artifacts().upload(mod);
			files.put(filePath(packageName, version, "mod"), new PromotedFile(filePath(packageName, version, "mod"), blob, MOD_TYPE, packageName, version, null, null, true));
		}
		PromotedFile infoFile = files.get(filePath(packageName, version, "info"));
		if (infoFile == null) {
			ObjectNode info = info(version, null);
			StoredBlob blob = this.services.artifacts().upload(Json.write(info).getBytes(StandardCharsets.UTF_8));
			files.put(filePath(packageName, version, "info"), new PromotedFile(filePath(packageName, version, "info"), blob, INFO_TYPE, packageName, version, null, null, true));
			metadata = Json.write(info);
		} else if (promotion.sourceKind() == RepositoryClass.REMOTE) {
			// The version of a remote repository only knows its version, the .info of the upstream has the time of the commit
			metadata = new String(this.services.artifacts().blobStore().read(infoFile.blob().sha256()), StandardCharsets.UTF_8);
		}
		return new PromotedVersion(packageName, version, plan.entity(), metadata, List.copyOf(files.values()), plan.tags());
	}
	
	/**
	 * A published version.<br>
	 *
	 * @param stored Whether it was stored, false if the identical zip was already stored as this version
	 * @param info The {@code .info} of the version
	 */
	private record Published(boolean stored, @NonNull ObjectNode info) {}
	
	/**
	 * Reads an optional part of a multipart upload, a file or a plain form field.<br>
	 */
	private static byte @Nullable [] part(@NonNull Context ctx, @NonNull String name, long max) throws IOException {
		UploadedFile file = ctx.uploadedFile(name);
		byte[] data;
		if (file != null) {
			try (InputStream input = file.content()) {
				data = input.readNBytes((int) max + 1);
			}
		} else {
			String value = ctx.formParam(name);
			data = value == null ? null : value.getBytes(StandardCharsets.UTF_8);
		}
		if (data != null && data.length > max) {
			throw HttpError.badRequest("Part " + name + " is larger than " + max + " bytes");
		}
		return data == null || data.length == 0 ? null : data;
	}

	/**
	 * Returns the {@code go.mod} of a version, its module directive has to name the module.<br>
	 * An uploaded {@code mod} has to be the {@code go.mod} of the zip, because the go command takes the module graph from the {@code .mod} and builds with the zip,
	 * and it checks both against {@code go.sum}. It is only needed for a module without {@code go.mod}, which otherwise gets a synthesized one.<br>
	 */
	private static byte @NonNull [] goMod(@NonNull String module, @NonNull ModuleZip zip, byte @Nullable [] uploaded) throws InvalidModuleException {
		byte[] mod;
		if (zip.goMod() != null) {
			if (uploaded != null && !Arrays.equals(uploaded, zip.goMod())) {
				throw new InvalidModuleException("the uploaded mod differs from the go.mod of the zip");
			}
			mod = zip.goMod();
		} else {
			mod = uploaded != null ? uploaded : GoModule.synthesizedGoMod(module);
		}
		String declared = GoModule.moduleDirective(new String(mod, StandardCharsets.UTF_8));
		if (declared == null) {
			throw new InvalidModuleException("go.mod has no module directive");
		}
		if (!declared.equals(module)) {
			throw new InvalidModuleException("go.mod declares the module path " + declared + " instead of " + module);
		}
		return mod;
	}

	/**
	 * Returns the {@code .info} of a version, the {@code Time} and {@code Origin} of an uploaded {@code info} are kept, the time defaults to now.<br>
	 */
	@NonNull
	static ObjectNode info(@NonNull String version, byte @Nullable [] uploaded) throws InvalidModuleException {
		ObjectNode info = Json.object();
		info.put("Version", version);
		String time = Instant.now().truncatedTo(ChronoUnit.SECONDS).toString();
		if (uploaded != null) {
			JsonNode node;
			try {
				node = Json.parse(uploaded);
			} catch (JacksonException e) {
				throw new InvalidModuleException("info is not json: " + e.getOriginalMessage());
			}
			if (!(node instanceof ObjectNode object)) {
				throw new InvalidModuleException("info is not a json object");
			}
			String declared = Json.text(object, "Version");
			if (declared != null && !declared.equals(version)) {
				throw new InvalidModuleException("info names the version " + declared + " instead of " + version);
			}
			String declaredTime = Json.text(object, "Time");
			if (declaredTime != null) {
				try {
					time = OffsetDateTime.parse(declaredTime).toInstant().toString();
				} catch (DateTimeParseException e) {
					throw new InvalidModuleException("info has an invalid Time, expected RFC 3339 such as 2026-01-01T12:00:00Z: " + declaredTime);
				}
			}
			info.put("Time", time);
			if (object.get("Origin") instanceof ObjectNode origin) {
				info.set("Origin", origin);
			}
			return info;
		}
		info.put("Time", time);
		return info;
	}

	/**
	 * Stores the files and the version in one transaction.<br>
	 *
	 * @return false if the identical zip is already stored as this version
	 * @throws HttpError 409 if the version exists with another zip
	 */
	private boolean store(@NonNull RepositoryEntity repository, @NonNull String module, @NonNull String version, @NonNull StoredBlob zip, @NonNull StoredBlob mod,
						  @NonNull StoredBlob info, @NonNull String metadata, @Nullable String createdBy) throws SqlException {
		try {
			return this.services.artifacts().transaction(work -> {
				if (this.services.packages().get(work, repository.id(), module, version) != null) {
					if (this.isStored(repository, module, version, zip)) {
						return false;
					}
					throw HttpError.conflict("Version " + version + " of " + module + " already exists, published versions are immutable");
				}
				this.services.artifacts().insert(work, repository.id(), filePath(module, version, "zip"), zip, ZIP_TYPE, module, version, null, createdBy);
				this.services.artifacts().insertCompanion(work, repository.id(), filePath(module, version, "mod"), mod, MOD_TYPE, module, version, createdBy);
				this.services.artifacts().insertCompanion(work, repository.id(), filePath(module, version, "info"), info, INFO_TYPE, module, version, createdBy);
				this.services.packages().create(work, repository.id(), module, version, metadata, createdBy);
				return true;
			});
		} catch (SqlException e) {
			// A concurrent upload of the same version committed first, the identical zip is not a conflict
			if (SqlErrors.isUniqueViolation(e)) {
				if (this.isStored(repository, module, version, zip)) {
					return false;
				}
				throw HttpError.conflict("Version " + version + " of " + module + " already exists, published versions are immutable");
			}
			throw e;
		}
	}

	private boolean isStored(@NonNull RepositoryEntity repository, @NonNull String module, @NonNull String version, @NonNull StoredBlob zip) throws SqlException {
		FileEntity existing = this.services.artifacts().get(repository.id(), filePath(module, version, "zip"));
		return existing != null && existing.sha256().equals(zip.sha256());
	}

	private void release(@NonNull RepositoryEntity repository, @NonNull List<StoredBlob> blobs) throws SqlException {
		this.services.artifacts().releaseBlobs(blobs.stream().map(blob -> PathRepositoryHandler.fakeFile(repository, blob)).toList());
	}

	/**
	 * Deletes a version with its files.<br>
	 * The checksum database of the go command remembers a version forever, so a version published again with other content fails the verification of every client
	 * that knows the old one, which is why versions can not be replaced and a deleted version should not be published again with other content.<br>
	 */
	private void delete(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String module, @NonNull String version) throws Exception {
		this.authorize(ctx, repository, AccessLevel.DELETE, module);
		boolean deleted = this.services.artifacts().transaction(work -> {
			boolean removed = this.services.packages().delete(work, repository.id(), module, version);
			removed |= this.services.artifacts().deleteVersion(work, repository.id(), module, version) > 0;
			return removed;
		});
		if (!deleted) {
			throw HttpError.notFound("No such version: " + module + "@" + version);
		}
		ctx.status(204);
	}
	//endregion

	/**
	 * The endpoints of a module, the file endpoints with the extension of their file.<br>
	 */
	enum Endpoint {
		LIST(""), LATEST(""), INFO("info"), MOD("mod"), ZIP("zip"), VERSION("");

		private final String extension;

		Endpoint(@NonNull String extension) {
			this.extension = extension;
		}

		@NonNull
		String extension() {
			return this.extension;
		}
	}

	/**
	 * A request for a module.<br>
	 *
	 * @param module The unescaped module path
	 * @param version The unescaped version, null for the list and latest endpoints
	 */
	record Target(@NonNull String module, @NonNull Endpoint endpoint, @Nullable String version) {}

	/**
	 * The versions of a module.<br>
	 *
	 * @param versions The versions, null if the module was not found
	 * @param status 200, or why the module was not found: 404 or 410 if it does not exist, 502 if an upstream did not answer
	 */
	private record Listing(@Nullable List<String> versions, int status) {}

	/**
	 * A json answer of a module.<br>
	 *
	 * @param content The json, null if it was not found
	 * @param status 200, or why it was not found: 404 or 410 if it does not exist, 502 if an upstream did not answer
	 */
	private record Answer(@Nullable String content, int status) {}
}
