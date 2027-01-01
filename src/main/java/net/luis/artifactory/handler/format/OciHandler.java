package net.luis.artifactory.handler.format;

import com.google.common.util.concurrent.Striped;
import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.AbortedResponse;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.ArtifactService;
import net.luis.artifactory.repository.MutableTags;
import net.luis.artifactory.repository.ProxyService;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.repository.WebhookEvent;
import net.luis.artifactory.repository.WebhookService;
import net.luis.artifactory.signing.CosignVerifier;
import net.luis.artifactory.signing.FileSignature;
import net.luis.artifactory.signing.SignatureService;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.TarReader;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.regex.Pattern;

/**
 * OCI distribution (Docker registry v2) api for container images and other OCI artifacts.<br>
 * <p>
 *     Docker only talks to {@code /v2/} at the root of a host, so the api is served at {@code /v2/{repository}/{image}/...}
 *     (the first component of the image name selects the repository), at {@code /v2/{image}/...} on a host mapped to the
 *     repository and at {@code /oci/{repository}/v2/{image}/...} for clients that support a path prefix.
 * </p>
 * <p>
 *     Storage layout in a repository:
 * </p>
 * <ul>
 *     <li>{@code blobs/sha256/{hex}}: layers and configs, shared by all images of the repository</li>
 *     <li>{@code {image}/manifests/sha256/{hex}}: manifests and indexes, recorded as version {@code sha256:{hex}} of the package {@code {image}}</li>
 *     <li>tags are dist tags of the package pointing to a manifest digest</li>
 * </ul>
 * <p>
 *     A remote repository is a pull through cache of an upstream registry: manifests and blobs are cached by digest in the same layout,
 *     tags are resolved at the upstream once their stored digest is older than the metadata time to live.
 *     A virtual repository resolves manifests and blobs in the order of its members and lists the union of their tags and images.
 * </p>
 */
public class OciHandler extends FormatHandler {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(OciHandler.class);
	private static final Pattern NAME = Pattern.compile("[a-z0-9]+(?:(?:\\.|_|__|-+)[a-z0-9]+)*(?:/[a-z0-9]+(?:(?:\\.|_|__|-+)[a-z0-9]+)*)*");
	private static final Pattern TAG = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9._-]{0,127}");
	private static final Pattern DIGEST = Pattern.compile("sha256:[a-f0-9]{64}");
	private static final int MAX_NAME_LENGTH = 255;
	/**
	 * Registries should accept manifests of at least 4 MiB according to the distribution spec.<br>
	 */
	private static final long MAX_MANIFEST_SIZE = 4 * 1024 * 1024;
	private static final int MAX_UPLOAD_SESSIONS = 1024;
	/**
	 * The open upload sessions of one user, so a single user can not use up the sessions of the server.<br>
	 * Docker pushes 5 layers of an image at once by default, this leaves room for many parallel pushes of one CI account.<br>
	 */
	private static final int MAX_UPLOAD_SESSIONS_PER_USER = 64;
	private static final int DEFAULT_PAGE_SIZE = 1000;
	/**
	 * The tag list of an upstream is read in pages, a virtual repository merges at most this many pages per member.<br>
	 */
	private static final int MAX_UPSTREAM_TAG_PAGES = 20;
	private static final int MAX_UPSTREAM_DOCUMENT = 16 * 1024 * 1024;
	/**
	 * Matches the age at which the blob store deletes the temporary file of an upload.<br>
	 */
	private static final Duration UPLOAD_MAX_AGE = Duration.ofHours(24);
	private static final String BLOB_CONTENT_TYPE = "application/octet-stream";
	/**
	 * Lifetime of a session created by the token endpoint for a password, clients fetch a new token once it expired.<br>
	 */
	private static final Duration TOKEN_LIFETIME = Duration.ofHours(1);
	/**
	 * Clients are told the token expires earlier than its session, so a request in flight never carries an expired session.<br>
	 */
	private static final Duration TOKEN_EXPIRY_MARGIN = Duration.ofMinutes(5);
	private static final String TOKEN_SERVICE = "LArtifactory";
	private static final String TOKEN_ATTRIBUTE = "artifactory.ociToken";
	/**
	 * Serializes the reference check and deletion of blobs (garbage collection and blob deletes) against manifest pushes of the same repository,
	 * otherwise a manifest could be committed for a blob that is deleted at the same time.<br>
	 */
	private static final Striped<ReadWriteLock> REFERENCE_LOCKS = Striped.readWriteLock(64);
	/**
	 * Set by the dispatcher for requests to the root {@code /v2/{repository}/...} api, the client side name then starts with the repository.<br>
	 */
	public static final String ROOT_ATTRIBUTE = "artifactory.ociRoot";
	/**
	 * The field of the metadata of a manifest version with the time a stored manifest was pushed again, the version keeps its creation time.<br>
	 */
	public static final String PUSHED_AT = "pushedAt";
	public static final String API_VERSION_HEADER = "Docker-Distribution-API-Version";
	public static final String API_VERSION = "registry/2.0";
	public static final String OCI_MANIFEST = "application/vnd.oci.image.manifest.v1+json";
	public static final String OCI_INDEX = "application/vnd.oci.image.index.v1+json";
	public static final String DOCKER_MANIFEST = "application/vnd.docker.distribution.manifest.v2+json";
	public static final String DOCKER_MANIFEST_LIST = "application/vnd.docker.distribution.manifest.list.v2+json";
	static final Set<String> INDEX_TYPES = Set.of(OCI_INDEX, DOCKER_MANIFEST_LIST);
	private static final Set<String> MANIFEST_TYPES = Set.of(OCI_MANIFEST, OCI_INDEX, DOCKER_MANIFEST, DOCKER_MANIFEST_LIST);
	private static final int MAX_UPLOAD_PROOFS = 100_000;
	private final Map<String, UploadSession> uploads = new ConcurrentHashMap<>();
	/**
	 * The blobs a caller uploaded for an image, by repository, image, username and digest, to the time of the upload.<br>
	 * A caller that may not read the whole repository may only reference a blob it uploaded for the image or one that an image it may read references,
	 * the upload proves that it has the content, while a digest alone could come from a build log of another image.<br>
	 */
	private final Map<String, Instant> uploadProofs = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Instant> eldest) {
			return this.size() > MAX_UPLOAD_PROOFS;
		}
	});
	private final OciSignatures signatures;
	private final OciUpstream upstream;
	
	public OciHandler(@NonNull Services services) {
		super(services);
		this.upstream = new OciUpstream(services);
		this.signatures = new OciSignatures(services, this);
	}
	
	@NonNull
	public static String blobPath(@NonNull String digest) {
		return "blobs/sha256/" + digest.substring("sha256:".length());
	}
	
	@NonNull
	public static String manifestPath(@NonNull String image, @NonNull String digest) {
		return image + "/manifests/sha256/" + digest.substring("sha256:".length());
	}
	
	public static boolean isValidName(@NonNull String name) {
		return name.length() <= MAX_NAME_LENGTH && NAME.matcher(name).matches();
	}
	
	/**
	 * Returns the digests of the blobs a manifest references (config and layers, foreign layers with urls excluded).<br>
	 */
	@NonNull
	public static List<String> referencedBlobs(@NonNull JsonNode manifest) {
		List<String> digests = new ArrayList<>();
		String config = Json.text(manifest.path("config"), "digest");
		if (config != null) {
			digests.add(config);
		}
		for (JsonNode layer : manifest.path("layers")) {
			String digest = Json.text(layer, "digest");
			if (digest != null && !layer.has("urls")) {
				digests.add(digest);
			}
		}
		return digests;
	}
	
	@NonNull
	static HttpError error(int status, @NonNull String code, @NonNull String message) {
		ObjectNode root = Json.object();
		root.putArray("errors").addObject().put("code", code).put("message", message);
		return HttpError.json(status, message, Json.write(root));
	}
	
	@NonNull
	private static String sha256(byte @NonNull [] data) {
		try {
			return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Missing digest algorithm SHA-256", e);
		}
	}
	
	@NonNull
	private static String range(long size) {
		return "0-" + Math.max(0, size - 1);
	}
	
	private static int pageSize(@NonNull Context ctx) {
		try {
			return Math.clamp(Integer.parseInt(Objects.requireNonNullElse(ctx.queryParam("n"), String.valueOf(DEFAULT_PAGE_SIZE))), 0, DEFAULT_PAGE_SIZE);
		} catch (NumberFormatException e) {
			return DEFAULT_PAGE_SIZE;
		}
	}
	
	/**
	 * Returns the page of the sorted values after {@code last}, a {@code Link} header to the next page is added if there are more values.<br>
	 */
	@NonNull
	private static List<String> page(@NonNull Context ctx, @NonNull SortedSet<String> values, @NonNull String url) {
		String last = ctx.queryParam("last");
		int size = pageSize(ctx);
		SortedSet<String> remaining = last == null ? values : values.tailSet(last + "\0");
		List<String> page = remaining.stream().limit(size).toList();
		if (remaining.size() > page.size() && !page.isEmpty()) {
			ctx.header("Link", "<" + url + "?n=" + size + "&last=" + java.net.URLEncoder.encode(page.getLast(), java.nio.charset.StandardCharsets.UTF_8) + ">; rel=\"next\"");
		}
		return page;
	}
	
	/**
	 * Whether an {@code Accept} header accepts the media type, a missing header accepts everything.<br>
	 */
	static boolean accepts(@Nullable String accept, @Nullable String mediaType) {
		if (accept == null || accept.isBlank() || mediaType == null) {
			return true;
		}
		for (String entry : accept.split(",")) {
			String type = entry.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
			if (type.equals(mediaType) || "*/*".equals(type) || "application/*".equals(type)) {
				return true;
			}
		}
		return false;
	}
	
	/**
	 * Returns the query of the next page of a {@code Link} header of a paginated list, null if the header links no next page.<br>
	 */
	@Nullable
	static String nextQuery(@Nullable String link) {
		if (link == null) {
			return null;
		}
		for (String entry : link.split(",(?=\\s*<)")) {
			int start = entry.indexOf('<');
			int end = entry.indexOf('>', start + 1);
			if (start < 0 || end < 0 || !entry.substring(end).replace(" ", "").contains("rel=\"next\"")) {
				continue;
			}
			String target = entry.substring(start + 1, end);
			int question = target.indexOf('?');
			return question < 0 ? null : target.substring(question + 1);
		}
		return null;
	}
	
	/**
	 * Returns the metadata of a manifest stored with its version: the media type, the referenced blobs, the artifact type, the subject and the annotations.<br>
	 * The blobs of an index are empty, its manifests reference them.<br>
	 */
	@NonNull
	static ObjectNode manifestMetadata(@NonNull JsonNode manifest, @NonNull String mediaType) {
		ObjectNode metadata = Json.object();
		metadata.put("mediaType", mediaType);
		ArrayNode blobs = metadata.putArray("blobs");
		if (!INDEX_TYPES.contains(mediaType)) {
			for (String digest : referencedBlobs(manifest)) {
				if (DIGEST.matcher(digest).matches()) {
					blobs.add(digest);
				}
			}
		}
		String artifactType = Json.text(manifest, "artifactType");
		if (artifactType == null && OCI_MANIFEST.equals(mediaType)) {
			artifactType = Json.text(manifest.path("config"), "mediaType");
		}
		if (artifactType != null) {
			metadata.put("artifactType", artifactType);
		}
		String subject = Json.text(manifest.path("subject"), "digest");
		if (subject != null && DIGEST.matcher(subject).matches()) {
			metadata.put("subject", subject);
		}
		if (manifest.path("annotations").isObject()) {
			metadata.set("annotations", manifest.get("annotations"));
		}
		return metadata;
	}
	
	@NonNull
	private static String mediaType(@Nullable String header, @NonNull JsonNode manifest) {
		String fromBody = Json.text(manifest, "mediaType");
		String fromHeader = header == null ? null : header.split(";", 2)[0].strip().toLowerCase(Locale.ROOT);
		if (fromHeader != null && !MANIFEST_TYPES.contains(fromHeader)) {
			fromHeader = null;
		}
		if (fromHeader != null && fromBody != null && !fromHeader.equals(fromBody)) {
			throw error(400, "MANIFEST_INVALID", "Content-Type " + fromHeader + " does not match the mediaType " + fromBody + " of the manifest");
		}
		String mediaType = fromHeader != null ? fromHeader : fromBody;
		if (mediaType == null) {
			// The mediaType field is optional in an OCI manifest, an index is recognized by its manifests list
			mediaType = manifest.has("manifests") ? OCI_INDEX : OCI_MANIFEST;
		}
		if (!MANIFEST_TYPES.contains(mediaType)) {
			throw error(400, "MANIFEST_INVALID", "Unsupported manifest media type: " + mediaType);
		}
		return mediaType;
	}
	
	/**
	 * Deletes the blobs of the OCI repositories that no manifest references and that are older than the given age.<br>
	 * The age protects blobs of a push in progress, its manifest is uploaded after all blobs.<br>
	 *
	 * @return The number of deleted blobs
	 */
	public static int collectGarbage(@NonNull Services services, @NonNull Duration minAge) throws SqlException {
		int deleted = 0;
		for (RepositoryEntity repository : services.repositories().list()) {
			if (RepositoryType.OCI.id().equals(repository.type())) {
				deleted += collectGarbage(services, repository, minAge);
			}
		}
		return deleted;
	}
	
	/**
	 * Deletes the blobs of one OCI repository that no manifest references and that are older than the given age, e.g. the layers of the manifests
	 * the cleanup of untagged manifests deleted.<br>
	 *
	 * @return The number of deleted blobs
	 */
	public static int collectGarbage(@NonNull Services services, @NonNull RepositoryEntity repository, @NonNull Duration minAge) throws SqlException {
		Instant threshold = Instant.now().minus(minAge);
		int deleted = 0;
		// Manifest pushes wait while the references are read and the blobs are deleted, the lock is reentrant for a caller that holds it already
		Lock lock = referenceLock(repository.name());
		lock.lock();
		try {
			Set<String> referenced = referencedDigests(services, repository);
			for (FileEntity file : services.artifacts().list(repository.name(), "blobs/sha256/")) {
				String digest = "sha256:" + file.path().substring("blobs/sha256/".length());
				if (file.createdAt().isBefore(threshold) && !referenced.contains(digest) && services.artifacts().delete(repository.name(), file.path())) {
					deleted++;
				}
			}
		} finally {
			lock.unlock();
		}
		return deleted;
	}
	
	/**
	 * The lock that keeps manifest pushes, uploads and promotions into an OCI repository waiting while its references are read and changed,
	 * e.g. by the blob garbage collection or the cleanup of untagged manifests. It is reentrant.<br>
	 */
	@NonNull
	public static Lock referenceLock(@NonNull String repository) {
		return REFERENCE_LOCKS.get(repository).writeLock();
	}
	
	/**
	 * Whether a tag is one cosign stores a signature, an attestation or an SBOM of a manifest at, it is no release of the image.<br>
	 */
	public static boolean isSignatureTag(@NonNull String tag) {
		return OciSignatures.isSignatureTag(tag);
	}
	
	/**
	 * Whether the media type is an index (manifest list), which lists manifests instead of blobs.<br>
	 */
	public static boolean isIndex(@Nullable String mediaType) {
		return mediaType != null && INDEX_TYPES.contains(mediaType);
	}
	
	/**
	 * Returns the digests of the manifests an index lists.<br>
	 */
	@NonNull
	public static List<String> indexedManifests(@NonNull JsonNode index) {
		List<String> digests = new ArrayList<>();
		for (JsonNode child : index.path("manifests")) {
			String digest = Json.text(child, "digest");
			if (digest != null && DIGEST.matcher(digest).matches()) {
				digests.add(digest);
			}
		}
		return digests;
	}
	
	/**
	 * Returns the digests of all blobs referenced by a manifest of the repository.<br>
	 */
	@NonNull
	private static Set<String> referencedDigests(@NonNull Services services, @NonNull RepositoryEntity repository) throws SqlException {
		Set<String> referenced = new HashSet<>();
		List<String> images = services.packages().packageNames(repository.name());
		for (List<PackageVersionEntity> versions : services.packages().versions(repository.name(), images).values()) {
			for (PackageVersionEntity version : versions) {
				Json.parseObject(version.metadata()).path("blobs").forEach(digest -> referenced.add(digest.asString()));
			}
		}
		return referenced;
	}
	
	/**
	 * Returns the error code of the distribution spec for a status, null if the spec defines none.<br>
	 */
	@Nullable
	private static String errorCode(int status) {
		return switch (status) {
			case 401 -> "UNAUTHORIZED";
			case 403 -> "DENIED";
			case 405 -> "UNSUPPORTED";
			case 413 -> "SIZE_INVALID";
			case 429 -> "TOOMANYREQUESTS";
			default -> null;
		};
	}
	
	/**
	 * Converts a plain error to the error format of the distribution spec and replaces the challenge of a 401 with the bearer challenge of the registry.<br>
	 */
	@NonNull
	HttpError translate(@NonNull Context ctx, @NonNull HttpError error, @Nullable RepositoryEntity repository) {
		// The token endpoint is not part of the distribution api, invalid credentials keep the basic challenge there
		if (Boolean.TRUE.equals(ctx.attribute(TOKEN_ATTRIBUTE))) {
			return error;
		}
		Map<String, String> headers = new HashMap<>(error.headers());
		if (error.status() == 401) {
			headers.keySet().removeIf("WWW-Authenticate"::equalsIgnoreCase);
			headers.put("WWW-Authenticate", this.bearerChallenge(ctx, repository));
		}
		String code = errorCode(error.status());
		boolean formatted = error.contentType() != null && error.contentType().startsWith("application/json");
		if (formatted || code == null) {
			return error.status() == 401 ? HttpError.json(401, error.getMessage(), Objects.requireNonNullElse(error.body(), ""), headers) : error;
		}
		ObjectNode root = Json.object();
		root.putArray("errors").addObject().put("code", code).put("message", Objects.requireNonNullElse(error.body(), error.getMessage()));
		return HttpError.json(error.status(), error.getMessage(), Json.write(root), headers);
	}
	
	/**
	 * The challenge of the token flow, clients fetch a token from the realm (anonymously if they have no credentials) and send it as bearer token.<br>
	 * A {@code Basic} challenge does not work for anonymous clients: Docker aborts every request without stored credentials after one.<br>
	 */
	@NonNull
	private String bearerChallenge(@NonNull Context ctx, @Nullable RepositoryEntity repository) {
		return "Bearer realm=\"" + this.tokenUrl(ctx, repository) + "\",service=\"" + TOKEN_SERVICE + "\"";
	}
	
	@NonNull
	private String tokenUrl(@NonNull Context ctx, @Nullable RepositoryEntity repository) {
		if (repository == null || this.isRoot(ctx)) {
			return Requests.baseUrl(ctx, this.services.config()) + "/v2/token";
		}
		return this.repositoryUrl(ctx, repository) + "/v2/token";
	}
	
	@Override
	@NonNull
	protected String challenge(@NonNull Context ctx, @NonNull RepositoryEntity repository) {
		return this.bearerChallenge(ctx, repository);
	}
	
	/**
	 * Hands out a bearer token for the credentials of the request, an anonymous token without credentials.<br>
	 * The token is not limited to the requested scope, every request is still authorized against the permissions of its user.<br>
	 */
	public void token(@NonNull Context ctx) throws SqlException {
		ctx.attribute(TOKEN_ATTRIBUTE, true);
		String method = Requests.method(ctx);
		if (!"GET".equals(method) && !"HEAD".equals(method)) {
			throw HttpError.methodNotAllowed();
		}
		String token = this.services.auth().bearerToken(ctx, TOKEN_LIFETIME);
		ObjectNode root = Json.object();
		root.put("token", token);
		root.put("access_token", token);
		root.put("expires_in", TOKEN_LIFETIME.minus(TOKEN_EXPIRY_MARGIN).toSeconds());
		root.put("issued_at", java.time.format.DateTimeFormatter.ISO_INSTANT.format(Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)));
		ctx.header("Cache-Control", "no-store");
		json(ctx, 200, root);
	}
	
	@Override
	public @NonNull RepositoryType type() {
		return RepositoryType.OCI;
	}
	
	@Override
	public void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		try {
			this.dispatch(ctx, repository, rawPath);
		} catch (HttpError e) {
			throw this.translate(ctx, e, repository);
		}
	}
	
	private void dispatch(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		ctx.header(API_VERSION_HEADER, API_VERSION);
		List<String> segments = Requests.decodedSegments(rawPath);
		if (segments.isEmpty() || !"v2".equals(segments.getFirst())) {
			throw error(404, "NAME_UNKNOWN", "OCI repositories are served below /v2/");
		}
		List<String> rest = segments.subList(1, segments.size());
		String method = Requests.method(ctx);
		boolean read = "GET".equals(method) || "HEAD".equals(method);
		int size = rest.size();
		
		if (rest.isEmpty()) {
			if (!read) {
				throw HttpError.methodNotAllowed();
			}
			this.ping(ctx);
		} else if (rest.equals(List.of("token")) && !this.isRoot(ctx)) {
			this.token(ctx);
		} else if (!read && this.classOf(repository) != RepositoryClass.LOCAL) {
			// Pushes, tag changes and deletes would change the upstream or the members, cached content is deleted with the management api
			this.authorizeAny(ctx, repository, AccessLevel.READ);
			throw readOnly();
		} else if (rest.equals(List.of("_catalog")) && !this.isRoot(ctx)) {
			if (!read) {
				throw HttpError.methodNotAllowed();
			}
			RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
			SortedSet<String> names = this.imageNames(access);
			ObjectNode root = Json.object();
			ArrayNode repositories = root.putArray("repositories");
			page(ctx, names, this.registryUrl(ctx, repository) + "_catalog").forEach(repositories::add);
			json(ctx, 200, root);
		} else if (size >= 3 && "blobs".equals(rest.get(size - 2)) && "uploads".equals(rest.get(size - 1))) {
			if (!"POST".equals(method)) {
				throw HttpError.methodNotAllowed();
			}
			this.startUpload(ctx, repository, this.image(rest, size - 2));
		} else if (size >= 4 && "blobs".equals(rest.get(size - 3)) && "uploads".equals(rest.get(size - 2))) {
			this.upload(ctx, repository, this.image(rest, size - 3), rest.getLast(), method);
		} else if (size >= 2 && "manifests".equals(rest.get(size - 2))) {
			this.manifest(ctx, repository, this.image(rest, size - 2), rest.getLast(), method);
		} else if (size >= 2 && "blobs".equals(rest.get(size - 2))) {
			this.blob(ctx, repository, this.image(rest, size - 2), rest.getLast(), method);
		} else if (size >= 2 && "referrers".equals(rest.get(size - 2))) {
			if (!read) {
				throw HttpError.methodNotAllowed();
			}
			this.referrers(ctx, repository, this.image(rest, size - 2), rest.getLast());
		} else if (size >= 3 && "tags".equals(rest.get(size - 2)) && "list".equals(rest.get(size - 1))) {
			if (!read) {
				throw HttpError.methodNotAllowed();
			}
			this.tags(ctx, repository, this.image(rest, size - 2));
		} else {
			throw error(404, "NAME_UNKNOWN", "Unknown registry endpoint");
		}
	}
	
	/**
	 * Answers the version check of a client, an anonymous client receives the bearer challenge so it learns where to fetch tokens.<br>
	 * A client without credentials fetches an anonymous token and reads public repositories with it, a client with credentials
	 * fetches a token for them, which is why the ping must not answer anonymous clients with 200.<br>
	 */
	public void ping(@NonNull Context ctx) throws SqlException {
		ctx.header(API_VERSION_HEADER, API_VERSION);
		if (this.services.auth().authenticate(ctx) == null) {
			throw HttpError.unauthorized("Bearer");
		}
		json(ctx, 200, Json.object());
	}
	
	/**
	 * Lists the images of all OCI repositories readable by the caller, prefixed with the repository name.<br>
	 */
	public void catalog(@NonNull Context ctx) throws SqlException {
		ctx.header(API_VERSION_HEADER, API_VERSION);
		AccessResolver resolver = this.services.auth().resolver(this.services.auth().authenticate(ctx));
		SortedSet<String> names = new TreeSet<>();
		for (RepositoryEntity repository : this.services.repositories().list()) {
			if (RepositoryType.OCI.id().equals(repository.type())) {
				RepositoryAccess access = resolver.access(repository);
				if (access.allowsAny(AccessLevel.READ)) {
					this.imageNames(access).forEach(image -> names.add(repository.name() + "/" + image));
				}
			}
		}
		ObjectNode root = Json.object();
		ArrayNode repositories = root.putArray("repositories");
		page(ctx, names, Requests.baseUrl(ctx, this.services.config()) + "/v2/_catalog").forEach(repositories::add);
		json(ctx, 200, root);
	}
	
	private boolean isRoot(@NonNull Context ctx) {
		return Boolean.TRUE.equals(ctx.attribute(ROOT_ATTRIBUTE));
	}
	
	/**
	 * Returns the images of a repository the caller may read: the stored images of a local repository, the cached images of a remote repository
	 * and the images of the members of a virtual repository that both the virtual repository and the member allow.<br>
	 */
	@NonNull
	private SortedSet<String> imageNames(@NonNull RepositoryAccess access) throws SqlException {
		RepositoryEntity repository = access.repository();
		SortedSet<String> names = new TreeSet<>();
		if (this.classOf(repository) == RepositoryClass.VIRTUAL) {
			for (RepositoryAccess member : this.members(repository, access.principal())) {
				for (String image : this.services.packages().packageNames(member.repository().name())) {
					if (member.allows(AccessLevel.READ, image) && access.allows(AccessLevel.READ, image)) {
						names.add(image);
					}
				}
			}
			return names;
		}
		for (String image : this.services.packages().packageNames(repository.name())) {
			if (access.allows(AccessLevel.READ, image)) {
				names.add(image);
			}
		}
		return names;
	}
	
	@NonNull
	private String image(@NonNull List<String> rest, int end) {
		String image = String.join("/", rest.subList(0, end));
		if (image.isEmpty()) {
			throw error(404, "NAME_UNKNOWN", "Missing image name, use {repository}/{image}");
		}
		if (!isValidName(image)) {
			throw error(400, "NAME_INVALID", "Invalid image name: " + image);
		}
		return image;
	}
	
	/**
	 * Returns the url of the registry api of the repository with a trailing slash, the image name is appended to it.<br>
	 */
	@NonNull
	private String registryUrl(@NonNull Context ctx, @NonNull RepositoryEntity repository) {
		if (this.isRoot(ctx)) {
			return Requests.baseUrl(ctx, this.services.config()) + "/v2/" + repository.name() + "/";
		}
		return this.repositoryUrl(ctx, repository) + "/v2/";
	}
	
	/**
	 * Returns the image name as the client sees it.<br>
	 */
	@NonNull
	private String clientName(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image) {
		return this.isRoot(ctx) ? repository.name() + "/" + image : image;
	}
	
	@NonNull
	private String requireDigest(@NonNull String digest) {
		if (!DIGEST.matcher(digest).matches()) {
			throw error(400, "DIGEST_INVALID", "Invalid or unsupported digest, only sha256 is supported: " + digest);
		}
		return digest;
	}
	
	//region Manifests
	private void manifest(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String reference, @NonNull String method) throws Exception {
		switch (method) {
			case "GET", "HEAD" -> this.getManifest(ctx, repository, image, reference);
			case "PUT" -> this.putManifest(ctx, repository, image, reference);
			case "DELETE" -> this.deleteManifest(ctx, repository, image, reference);
			default -> throw HttpError.methodNotAllowed();
		}
	}
	
	private void getManifest(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String reference) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.READ, image);
		ResolvedManifest manifest = null;
		if (DIGEST.matcher(reference).matches() || TAG.matcher(reference).matches()) {
			manifest = this.resolveManifest(repository, this.classOf(repository), principal, image, reference, ctx.header("Accept"));
		}
		if (manifest == null) {
			throw error(404, "MANIFEST_UNKNOWN", "Unknown manifest " + this.clientName(ctx, repository, image) + ":" + reference);
		}
		if (this.requiresSignature(repository, principal, image)) {
			this.signatures.require(repository, this.classOf(repository), principal, image, reference, manifest);
		}
		ctx.header("Docker-Content-Digest", manifest.digest());
		if (manifest.file() != null) {
			this.remoteContent.serve(ctx, manifest.file(), manifest.mediaType());
		} else {
			byte[] content = Objects.requireNonNull(manifest.content());
			String etag = "\"" + manifest.digest().substring("sha256:".length()) + "\"";
			ctx.header("ETag", etag);
			if (etag.equals(ctx.header("If-None-Match"))) {
				ctx.status(304);
			} else {
				ctx.status(200);
				ctx.header("Content-Length", String.valueOf(content.length));
				if (!Requests.isHead(ctx)) {
					ctx.result(content);
				}
			}
		}
		// Jetty appends a charset to +json types, clients compare the media type of a manifest literally
		ctx.res().setCharacterEncoding(null);
		ctx.res().setHeader("Content-Type", manifest.mediaType());
	}
	
	/**
	 * Resolves a manifest by tag or digest: the stored manifest of a local repository, the cached or upstream manifest of a remote repository,
	 * or the manifest of the first member of a virtual repository that allows the caller to read the image and has it.<br>
	 *
	 * @param accept The {@code Accept} header of the client, passed to the upstream
	 * @return The manifest, null if it is not found
	 */
	/**
	 * Whether a pull of a manifest of the image needs a valid signature: the repository requires signatures and the caller may not push the image.<br>
	 * A caller that may push reads unsigned manifests, because cosign and Notation read the manifest they sign after it was pushed,
	 * and the caller could push the same content again anyway.<br>
	 */
	private boolean requiresSignature(@NonNull RepositoryEntity repository, @Nullable Principal principal, @NonNull String image) throws SqlException {
		if (this.services.signatures().policy(repository.name()) != SignatureService.Policy.REQUIRE) {
			return false;
		}
		return this.classOf(repository) != RepositoryClass.LOCAL || !this.services.auth().access(principal, repository).allows(AccessLevel.WRITE, image);
	}
	
	@Nullable
	ResolvedManifest resolveManifest(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image, @NonNull String reference,
											 @Nullable String accept) throws Exception {
		switch (kind) {
			case LOCAL -> {
				String digest = DIGEST.matcher(reference).matches() ? reference : this.services.packages().tags(repository.name(), image).get(reference);
				FileEntity file = digest == null ? null : this.services.artifacts().get(repository.name(), manifestPath(image, digest));
				return file == null ? null : new ResolvedManifest(digest, file.contentType(), new RemoteContent.RemoteFile(file, true), null);
			}
			case REMOTE -> {
				return this.remoteManifest(repository, image, reference, accept);
			}
			case VIRTUAL -> {
				for (RepositoryAccess member : this.members(repository, principal, image)) {
					RepositoryClass memberKind = this.classOf(member.repository());
					ResolvedManifest manifest = this.resolveManifest(member.repository(), memberKind, principal, image, reference, accept);
					if (manifest != null) {
						// A member that requires signatures refuses its unsigned manifests also through a virtual repository
						if (this.requiresSignature(member.repository(), principal, image)) {
							this.signatures.require(member.repository(), memberKind, principal, image, reference, manifest);
						}
						return manifest;
					}
				}
				return null;
			}
		}
		return null;
	}
	
	private void putManifest(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String reference) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.WRITE, image);
		boolean byDigest = DIGEST.matcher(reference).matches();
		if (!byDigest && !TAG.matcher(reference).matches()) {
			throw error(400, "TAG_INVALID", "Invalid tag: " + reference);
		}
		byte[] body = this.services.bodies().bounded(ctx, MAX_MANIFEST_SIZE);
		String digest = sha256(body);
		if (byDigest && !reference.equals(digest)) {
			throw error(400, "DIGEST_INVALID", "The manifest has the digest " + digest + ", not " + reference);
		}
		
		JsonNode manifest;
		try {
			manifest = Json.parse(body);
		} catch (JacksonException e) {
			throw error(400, "MANIFEST_INVALID", "The manifest is not valid json");
		}
		if (!manifest.isObject() || manifest.path("schemaVersion").asInt(0) != 2) {
			throw error(400, "MANIFEST_INVALID", "Only manifests with schemaVersion 2 are supported");
		}
		String mediaType = mediaType(ctx.header("Content-Type"), manifest);
		// The references are checked and the manifest is committed while no blob of the repository can be deleted
		Lock lock = REFERENCE_LOCKS.get(repository.name()).readLock();
		lock.lock();
		try {
			this.commitManifest(ctx, repository, image, reference, byDigest, principal, body, digest, manifest, mediaType);
		} finally {
			lock.unlock();
		}
	}
	
	private void commitManifest(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String reference, boolean byDigest, @Nullable Principal principal, byte @NonNull [] body, @NonNull String digest, @NonNull JsonNode manifest, @NonNull String mediaType) throws Exception {
		ObjectNode metadata = this.recordManifest(repository, image, byDigest ? null : reference, principal, body, digest, manifest, mediaType);
		String subject = Json.text(metadata, "subject");
		if (subject != null) {
			ctx.header("OCI-Subject", subject);
		}
		ctx.header("Location", this.registryUrl(ctx, repository) + image + "/manifests/" + digest);
		ctx.header("Docker-Content-Digest", digest);
		ctx.status(201).result("");
	}
	
	/**
	 * Whether an existing tag of the repository can be moved to another manifest, either because the repository allows redeploys
	 * or because the tag matches one of its mutable tag patterns (e.g. {@code latest}).<br>
	 * The tags cosign stores signatures, attestations and SBOMs at ({@code sha256-<hex>.sig}) move if the new manifest keeps every layer descriptor of the current one unchanged,
	 * which is how cosign adds a signature, so a caller that may push can not replace the signatures of a released image.
	 * The whole descriptor is compared, not only its digest: cosign keeps the signature in the annotations of the descriptor and the layer blob is the unsigned payload.<br>
	 *
	 * @param current The digest of the manifest the tag points to
	 * @param digest The digest of the manifest the tag should point to, stored in the repository in the transaction
	 */
	private boolean mayMoveTag(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String tag, @NonNull String current, @NonNull String digest) throws SqlException {
		if (repository.allowRedeploy() || MutableTags.parse(repository.mutableTags()).matches(tag)) {
			return true;
		}
		if (!OciSignatures.isSignatureTag(tag)) {
			return false;
		}
		JsonNode previous = this.storedManifest(work, repository, image, current);
		JsonNode next = this.storedManifest(work, repository, image, digest);
		if (previous == null) {
			return true;
		}
		if (next == null) {
			return false;
		}
		// Json nodes compare deeply and objects ignore the order of their fields, digest, media type, size and annotations have to be kept
		Set<JsonNode> layers = new HashSet<>();
		for (JsonNode layer : next.path("layers")) {
			layers.add(layer);
		}
		for (JsonNode layer : previous.path("layers")) {
			if (!layers.contains(layer)) {
				return false;
			}
		}
		return true;
	}
	
	/**
	 * Reads a stored manifest of the repository in the transaction.<br>
	 *
	 * @return The manifest, null if it is not stored or is not a json object
	 */
	@Nullable
	private JsonNode storedManifest(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String digest) throws SqlException {
		FileEntity file = this.services.artifacts().get(work, repository.name(), manifestPath(image, digest));
		if (file == null) {
			return null;
		}
		try {
			JsonNode manifest = Json.parse(this.services.artifacts().blobStore().read(file.sha256()));
			return manifest.isObject() ? manifest : null;
		} catch (JacksonException e) {
			return null;
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read the manifest " + digest + " of " + image, e);
		}
	}
	
	/**
	 * Points a tag to a manifest in the transaction that records the manifest, the tag is locked while it is checked and moved,
	 * so two concurrent pushes of an immutable tag can not both see it as free.<br>
	 * A tag that was created or moved is announced to the webhooks once the transaction was committed.<br>
	 *
	 * @param actor The user that sets the tag, null if unknown
	 * @return Whether the tag was created or moved, false if it already points to the manifest
	 * @throws HttpError 409 if the tag points to another manifest and may not be moved
	 */
	private boolean pointTag(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String tag, @NonNull String digest, @Nullable String actor) throws SqlException {
		String current = this.services.packages().claimTag(work, repository.name(), image, tag, digest);
		if (current == null) {
			this.announceTag(work, repository, image, tag, digest, actor);
			return true;
		}
		if (current.equals(digest)) {
			return false;
		}
		if (!this.mayMoveTag(work, repository, image, tag, current, digest)) {
			throw error(409, "DENIED", "Tag " + tag + " of " + image + " already exists in repository " + repository.name() + ", the repository does not allow redeploys and the tag matches none of its mutable tag patterns"
				+ (OciSignatures.isSignatureTag(tag) ? ", a signature tag only accepts a manifest that keeps the signatures of the current one" : ""));
		}
		this.services.packages().setTag(work, repository.name(), image, tag, digest);
		this.announceTag(work, repository, image, tag, digest, actor);
		return true;
	}
	
	/**
	 * Notifies the webhooks about a tag once the transaction was committed, the tags cosign stores signatures at are left out because they are no release of the image.<br>
	 */
	private void announceTag(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String tag, @NonNull String digest, @Nullable String actor) {
		if (OciSignatures.isSignatureTag(tag)) {
			return;
		}
		work.afterCommit(() -> this.services.webhooks().dispatch(WebhookEvent.of(WebhookService.PACKAGE_TAGGED, repository.name(), image + ":" + tag)
			.with("package", image).with("tag", tag).with("digest", digest).with("actor", actor)));
	}
	
	/**
	 * Records a manifest after checking that its references exist, and points the tag to it, the caller holds the read lock of the references.<br>
	 *
	 * @param tag The tag, null for a manifest pushed by digest
	 * @return The metadata of the manifest
	 * @throws HttpError 409 if the tag points to another manifest, the repository does not allow redeploys and the tag is not mutable
	 */
	@NonNull
	private ObjectNode recordManifest(@NonNull RepositoryEntity repository, @NonNull String image, @Nullable String tag, @Nullable Principal principal, byte @NonNull [] body, @NonNull String digest,
									  @NonNull JsonNode manifest, @NonNull String mediaType) throws Exception {
		StoredBlob blob = this.services.artifacts().upload(body);
		return this.services.artifacts().transaction(work -> this.recordManifest(work, repository, image, tag, principal, blob, digest, manifest, mediaType));
	}
	
	@NonNull
	private ObjectNode recordManifest(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String image, @Nullable String tag, @Nullable Principal principal, @NonNull StoredBlob blob,
									  @NonNull String digest, @NonNull JsonNode manifest, @NonNull String mediaType) throws SqlException {
		ObjectNode metadata = this.validateReferences(work, repository, image, principal, manifest, mediaType);
		metadata.put("size", blob.size());
		String path = manifestPath(image, digest);
		if (this.services.artifacts().get(work, repository.name(), path) == null) {
			this.services.artifacts().put(work, repository.name(), path, blob, mediaType, image, digest, null, username(principal));
		}
		if (!this.services.packages().ensure(work, repository.name(), image, digest, Json.write(metadata), username(principal))) {
			// A push of a stored manifest restarts its minimum age for the cleanup of untagged manifests, so an index pushed right after it can rely on it
			metadata.put(PUSHED_AT, Instant.now().toString());
			this.services.packages().updateMetadata(work, repository.name(), image, digest, Json.write(metadata));
		}
		if (tag != null) {
			this.pointTag(work, repository, image, tag, digest, username(principal));
		}
		return metadata;
	}
	
	/**
	 * Checks that the blobs (or for an index the manifests) referenced by the manifest exist and returns the metadata of the manifest.<br>
	 * A caller that may not read the whole repository may only reference blobs it uploaded for the image or that an image it may read references,
	 * a blob it can not prove to know is reported like a blob that does not exist, so the push tells nothing about the blobs of other images.<br>
	 */
	@NonNull
	private ObjectNode validateReferences(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String image, @Nullable Principal principal, @NonNull JsonNode manifest,
										  @NonNull String mediaType) throws SqlException {
		if (INDEX_TYPES.contains(mediaType)) {
			JsonNode manifests = manifest.path("manifests");
			if (!manifests.isArray()) {
				throw error(400, "MANIFEST_INVALID", "An index needs a manifests list");
			}
			for (JsonNode child : manifests) {
				String digest = this.requireDigest(Json.text(child, "digest", ""));
				if (this.services.artifacts().get(work, repository.name(), manifestPath(image, digest)) == null) {
					throw error(400, "MANIFEST_BLOB_UNKNOWN", "Referenced manifest " + digest + " is unknown, push it first");
				}
			}
		} else {
			if (!manifest.path("config").isObject() || !manifest.path("layers").isArray()) {
				throw error(400, "MANIFEST_INVALID", "An image manifest needs a config and a layers list");
			}
			RepositoryAccess access = null;
			for (String digest : referencedBlobs(manifest)) {
				this.requireDigest(digest);
				boolean known = this.services.artifacts().get(work, repository.name(), blobPath(digest)) != null;
				if (known) {
					access = access == null ? this.services.auth().access(principal, repository) : access;
					known = access.allows(AccessLevel.READ) || this.mayReference(access, image, digest);
				}
				if (!known) {
					throw error(400, "MANIFEST_BLOB_UNKNOWN", "Referenced blob " + digest + " is unknown, push it first");
				}
			}
		}
		String subject = Json.text(manifest.path("subject"), "digest");
		if (subject != null) {
			this.requireDigest(subject);
		}
		return manifestMetadata(manifest, mediaType);
	}
	
	/**
	 * Whether a caller restricted to some images may reference a blob of the repository: it uploaded the blob for the image,
	 * or a manifest of an image it may read references the blob.<br>
	 */
	private boolean mayReference(@NonNull RepositoryAccess access, @NonNull String image, @NonNull String digest) throws SqlException {
		RepositoryEntity repository = access.repository();
		Instant uploaded = this.uploadProofs.get(uploadProofKey(repository, image, access.principal(), digest));
		if (uploaded != null && uploaded.isAfter(Instant.now().minus(UPLOAD_MAX_AGE))) {
			return true;
		}
		// One query for the manifests whose metadata names the digest, instead of one per image of the repository
		for (PackageVersionEntity version : this.services.packages().versionsWithMetadataContaining(repository.name(), "\"" + digest + "\"")) {
			if (access.allows(AccessLevel.READ, version.packageName()) && references(version, digest)) {
				return true;
			}
		}
		return false;
	}
	
	@NonNull
	private static String uploadProofKey(@NonNull RepositoryEntity repository, @NonNull String image, @Nullable Principal principal, @NonNull String digest) {
		return repository.name() + "\n" + image + "\n" + Objects.requireNonNullElse(username(principal), "") + "\n" + digest;
	}
	
	private void deleteManifest(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String reference) throws Exception {
		this.authorize(ctx, repository, AccessLevel.DELETE, image);
		if (!DIGEST.matcher(reference).matches()) {
			if (!TAG.matcher(reference).matches() || !this.services.packages().deleteTag(repository.name(), image, reference)) {
				throw error(404, "MANIFEST_UNKNOWN", "Unknown tag " + reference);
			}
			ctx.status(202).result("");
			return;
		}
		boolean deleted = this.services.artifacts().transaction(work -> {
			boolean removed = this.services.packages().delete(work, repository.name(), image, reference);
			removed |= this.services.artifacts().delete(work, repository.name(), manifestPath(image, reference));
			for (Map.Entry<String, String> tag : this.services.packages().tags(work, repository.name(), image).entrySet()) {
				if (tag.getValue().equals(reference)) {
					this.services.packages().deleteTag(work, repository.name(), image, tag.getKey());
				}
			}
			return removed;
		});
		if (!deleted) {
			throw error(404, "MANIFEST_UNKNOWN", "Unknown manifest " + reference);
		}
		ctx.status(202).result("");
	}
	
	private void tags(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.READ, image);
		RepositoryClass kind = this.classOf(repository);
		if (kind == RepositoryClass.REMOTE && this.remoteTagList(ctx, repository, image)) {
			return;
		}
		SortedSet<String> tags = this.tagNames(repository, kind, principal, image);
		if (tags == null) {
			throw error(404, "NAME_UNKNOWN", "Unknown image " + this.clientName(ctx, repository, image));
		}
		ObjectNode root = Json.object();
		root.put("name", this.clientName(ctx, repository, image));
		ArrayNode list = root.putArray("tags");
		page(ctx, tags, this.registryUrl(ctx, repository) + image + "/tags/list").forEach(list::add);
		json(ctx, 200, root);
	}
	
	/**
	 * Returns all tags of an image: the stored tags of a local repository, the upstream tags of a remote repository (the cached tags while the upstream
	 * does not answer), or the union of the tags of the members of a virtual repository that allow the caller to read the image.<br>
	 *
	 * @return The tags, null if the image is unknown
	 */
	@Nullable
	private SortedSet<String> tagNames(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image) throws Exception {
		if (kind == RepositoryClass.VIRTUAL) {
			SortedSet<String> union = null;
			for (RepositoryAccess member : this.members(repository, principal, image)) {
				SortedSet<String> tags = this.tagNames(member.repository(), this.classOf(member.repository()), principal, image);
				if (tags != null) {
					union = union == null ? new TreeSet<>() : union;
					union.addAll(tags);
				}
			}
			return union;
		}
		if (kind == RepositoryClass.REMOTE) {
			SortedSet<String> tags = this.upstreamTags(this.remoteConfig(repository), image);
			if (tags != null) {
				return tags;
			}
		}
		SortedSet<String> tags = new TreeSet<>(this.services.packages().tags(repository.name(), image).keySet());
		return tags.isEmpty() && this.services.packages().versions(repository.name(), image).isEmpty() ? null : tags;
	}
	//endregion
	
	private void referrers(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String digest) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.READ, image);
		this.requireDigest(digest);
		String artifactType = ctx.queryParam("artifactType");
		Map<String, JsonNode> descriptors = this.referrerDescriptors(repository, this.classOf(repository), principal, image, digest, artifactType);
		if (descriptors == null) {
			// Clients fall back to the tag schema of the referrers, which is resolved through the upstream like any other tag
			throw error(404, "NAME_UNKNOWN", "The upstream of " + repository.name() + " does not support the referrers api");
		}
		ObjectNode root = Json.object();
		root.put("schemaVersion", 2);
		root.put("mediaType", OCI_INDEX);
		ArrayNode manifests = root.putArray("manifests");
		descriptors.values().forEach(manifests::add);
		if (artifactType != null) {
			ctx.header("OCI-Filters-Applied", "artifactType");
		}
		ctx.status(200).contentType(OCI_INDEX).result(Json.write(root));
		// Jetty appends a charset to +json types, oras compares the media type of the referrers response literally
		ctx.res().setCharacterEncoding(null);
		ctx.res().setHeader("Content-Type", OCI_INDEX);
	}
	
	/**
	 * Returns the descriptors of the manifests that refer to a manifest by digest: the stored referrers of a local repository, the referrers the upstream
	 * of a remote repository lists (the cached ones while it does not answer), or the referrers of all members of a virtual repository, the first member wins per digest.<br>
	 *
	 * @return The descriptors by digest, null if the upstream of a remote repository does not support the referrers api
	 */
	@Nullable
	Map<String, JsonNode> referrerDescriptors(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image, @NonNull String digest,
													  @Nullable String artifactType) throws Exception {
		Map<String, JsonNode> descriptors = new LinkedHashMap<>();
		if (kind == RepositoryClass.VIRTUAL) {
			for (RepositoryAccess member : this.members(repository, principal, image)) {
				Map<String, JsonNode> found = this.referrerDescriptors(member.repository(), this.classOf(member.repository()), principal, image, digest, artifactType);
				if (found != null) {
					found.forEach(descriptors::putIfAbsent);
				}
			}
			return descriptors;
		}
		if (kind == RepositoryClass.REMOTE) {
			String query = artifactType == null ? null : "artifactType=" + java.net.URLEncoder.encode(artifactType, java.nio.charset.StandardCharsets.UTF_8);
			ProxyService.Response response = this.upstream.open(this.remoteConfig(repository), "GET", image, "referrers/" + digest, query, Map.of("Accept", OCI_INDEX));
			if (response != null) {
				try (response) {
					if (response.status() != 200) {
						return null;
					}
					for (JsonNode descriptor : Json.parse(response.body().readNBytes(MAX_UPSTREAM_DOCUMENT)).path("manifests")) {
						String referrer = Json.text(descriptor, "digest");
						// The filter is applied here as well, an upstream may ignore it
						if (referrer != null && (artifactType == null || artifactType.equals(Json.text(descriptor, "artifactType")))) {
							descriptors.putIfAbsent(referrer, descriptor);
						}
					}
					return descriptors;
				} catch (IOException | JacksonException e) {
					LOGGER.warn("Failed to read the referrers of {} from the upstream of {}: {}", image, repository.name(), e.getMessage());
				}
			}
		}
		for (PackageVersionEntity version : this.services.packages().versions(repository.name(), image)) {
			ObjectNode metadata = Json.parseObject(version.metadata());
			if (!digest.equals(Json.text(metadata, "subject")) || (artifactType != null && !artifactType.equals(Json.text(metadata, "artifactType")))) {
				continue;
			}
			ObjectNode descriptor = Json.object();
			descriptor.put("mediaType", Json.text(metadata, "mediaType", OCI_MANIFEST));
			descriptor.put("digest", version.version());
			descriptor.put("size", metadata.path("size").asLong());
			if (metadata.has("artifactType")) {
				descriptor.put("artifactType", Json.text(metadata, "artifactType"));
			}
			if (metadata.has("annotations")) {
				descriptor.set("annotations", metadata.get("annotations"));
			}
			descriptors.put(version.version(), descriptor);
		}
		return descriptors;
	}
	
	//region Blobs
	private void blob(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String digest, @NonNull String method) throws Exception {
		switch (method) {
			case "GET", "HEAD" -> {
				RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
				if (!access.allows(AccessLevel.READ, image)) {
					throw access.forbidden(AccessLevel.READ, image);
				}
				if (!this.serveBlob(ctx, access, this.classOf(repository), image, this.requireDigest(digest))) {
					throw error(404, "BLOB_UNKNOWN", "Unknown blob " + digest);
				}
			}
			case "DELETE" -> {
				this.authorize(ctx, repository, AccessLevel.DELETE);
				this.requireDigest(digest);
				Lock lock = REFERENCE_LOCKS.get(repository.name()).writeLock();
				lock.lock();
				try {
					// Deleting a referenced blob is allowed by the spec, but leaves a manifest that is served and can not be pulled
					if (referencedDigests(this.services, repository).contains(digest)) {
						throw error(409, "DENIED", "Blob " + digest + " is referenced by a manifest, delete the manifest first");
					}
					if (!this.services.artifacts().delete(repository.name(), blobPath(digest))) {
						throw error(404, "BLOB_UNKNOWN", "Unknown blob " + digest);
					}
				} finally {
					lock.unlock();
				}
				ctx.status(202).result("");
			}
			default -> throw HttpError.methodNotAllowed();
		}
	}
	
	/**
	 * Serves a blob: the stored blob of a local repository, the cached or upstream blob of a remote repository,
	 * or the blob of the first member of a virtual repository that allows the caller to read the image and has it.<br>
	 * Blobs are shared by all images of a repository, a caller restricted to some images only reads the stored blobs their manifests reference,
	 * a remote repository asks the upstream for the blob of the image instead, which answers only for a blob of that image.<br>
	 *
	 * @return true if the request was served
	 */
	private boolean serveBlob(@NonNull Context ctx, @NonNull RepositoryAccess access, @NonNull RepositoryClass kind, @NonNull String image, @NonNull String digest) throws Exception {
		RepositoryEntity repository = access.repository();
		if (kind == RepositoryClass.VIRTUAL) {
			for (RepositoryAccess member : this.members(repository, access.principal(), image)) {
				if (this.serveBlob(ctx, member, this.classOf(member.repository()), image, digest)) {
					return true;
				}
			}
			return false;
		}
		FileEntity file = this.services.artifacts().get(repository.name(), blobPath(digest));
		if (file != null && (access.allows(AccessLevel.READ) || this.referencedBy(repository, image, digest))) {
			ctx.header("Docker-Content-Digest", digest);
			this.services.artifacts().serve(ctx, file, BLOB_CONTENT_TYPE);
			return true;
		}
		return kind == RepositoryClass.REMOTE && this.remoteBlob(ctx, repository, this.remoteConfig(repository), image, digest, file != null);
	}
	
	/**
	 * Reads a small blob of an image, the stored blob of a local repository, the cached or upstream blob of a remote repository or the blob of the first member
	 * of a virtual repository that has it, e.g. the payload of a signature.<br>
	 *
	 * @return The content, null if the blob is not found, larger than the limit or does not match its digest
	 */
	byte @Nullable [] readBlob(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image, @NonNull String digest, int limit) throws Exception {
		if (!DIGEST.matcher(digest).matches()) {
			return null;
		}
		if (kind == RepositoryClass.VIRTUAL) {
			for (RepositoryAccess member : this.members(repository, principal, image)) {
				byte[] content = this.readBlob(member.repository(), this.classOf(member.repository()), principal, image, digest, limit);
				if (content != null) {
					return content;
				}
			}
			return null;
		}
		FileEntity file = this.services.artifacts().get(repository.name(), blobPath(digest));
		if (file != null) {
			return file.size() > limit ? null : this.services.artifacts().blobStore().read(file.sha256());
		}
		if (kind != RepositoryClass.REMOTE) {
			return null;
		}
		ProxyService.Response response = this.upstream.open(this.remoteConfig(repository), "GET", image, "blobs/" + digest, null, Map.of());
		if (response == null) {
			return null;
		}
		try (response) {
			byte[] content = response.status() == 200 ? response.body().readNBytes(limit + 1) : null;
			return content == null || content.length > limit || !digest.equals(sha256(content)) ? null : content;
		} catch (IOException e) {
			LOGGER.warn("Failed to read the blob {} of {} from the upstream of {}: {}", digest, image, repository.name(), e.getMessage());
			return null;
		}
	}
	
	private void startUpload(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.WRITE, image);
		String blobUrl = this.registryUrl(ctx, repository) + image + "/blobs/";
		
		// Blobs are shared by all images of a repository, a mount from another image of it always succeeds.
		// A caller restricted to some images uploads instead, a mount would tell it whether a blob of another image exists
		String mount = ctx.queryParam("mount");
		if (mount != null && DIGEST.matcher(mount).matches() && this.services.auth().access(principal, repository).allows(AccessLevel.READ)
			&& this.services.artifacts().get(repository.name(), blobPath(mount)) != null) {
			this.created(ctx, blobUrl, mount);
			return;
		}
		
		String digest = ctx.queryParam("digest");
		if (digest != null) {
			this.requireDigest(digest);
			StoredBlob blob;
			try (InputStream input = ctx.bodyInputStream()) {
				blob = this.services.artifacts().upload(input);
			}
			this.commitBlob(repository, principal, image, blob, digest);
			this.created(ctx, blobUrl, digest);
			return;
		}
		
		this.pruneUploads();
		if (this.uploads.size() >= MAX_UPLOAD_SESSIONS) {
			throw error(429, "TOOMANYREQUESTS", "Too many concurrent uploads, try again later");
		}
		String owner = username(principal);
		if (this.uploads.values().stream().filter(session -> Objects.equals(session.username, owner)).count() >= MAX_UPLOAD_SESSIONS_PER_USER) {
			throw error(429, "TOOMANYREQUESTS", "Too many concurrent uploads of this user, finish or cancel some of them first");
		}
		String id = UUID.randomUUID().toString();
		Path file = this.services.artifacts().blobStore().createTemporaryFile("oci-upload-");
		this.uploads.put(id, new UploadSession(repository.name(), image, username(principal), file));
		// Clearing the temporary directory by hand skips the files of open upload sessions
		this.services.artifacts().blobStore().retainTemporaryFile(file);
		ctx.header("Location", blobUrl + "uploads/" + id);
		ctx.header("Range", "0-0");
		ctx.header("Docker-Upload-UUID", id);
		ctx.status(202).result("");
	}
	
	private void upload(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String id, @NonNull String method) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.WRITE, image);
		UploadSession session = this.uploads.get(id);
		if (session == null || !session.repository.equals(repository.name()) || !session.image.equals(image) || !Objects.equals(session.username, username(principal)) || !Files.exists(session.file)) {
			throw error(404, "BLOB_UPLOAD_UNKNOWN", "Unknown upload " + id);
		}
		String uploadUrl = this.registryUrl(ctx, repository) + image + "/blobs/uploads/" + id;
		ctx.header("Docker-Upload-UUID", id);
		
		synchronized (session) {
			switch (method) {
				case "GET", "HEAD" -> {
					ctx.header("Location", uploadUrl);
					ctx.header("Range", range(session.size));
					ctx.status(204).result("");
				}
				case "PATCH" -> {
					String contentRange = ctx.header("Content-Range");
					if (contentRange != null && !contentRange.isBlank()) {
						String start = contentRange.strip().replaceFirst("^bytes[ =]", "").split("-", 2)[0].strip();
						if (!start.equals(String.valueOf(session.size))) {
							ctx.header("Location", uploadUrl);
							ctx.header("Range", range(session.size));
							throw error(416, "BLOB_UPLOAD_INVALID", "Chunk does not start at offset " + session.size);
						}
					}
					this.append(ctx, session);
					ctx.header("Location", uploadUrl);
					ctx.header("Range", range(session.size));
					ctx.status(202).result("");
				}
				case "PUT" -> {
					String digest = this.requireDigest(Objects.requireNonNullElse(ctx.queryParam("digest"), ""));
					this.append(ctx, session);
					StoredBlob blob;
					try (InputStream input = Files.newInputStream(session.file)) {
						blob = this.services.artifacts().upload(input);
					}
					this.closeUpload(id, session);
					this.commitBlob(repository, principal, image, blob, digest);
					this.created(ctx, this.registryUrl(ctx, repository) + image + "/blobs/", digest);
				}
				case "DELETE" -> {
					this.closeUpload(id, session);
					ctx.status(204).result("");
				}
				default -> throw HttpError.methodNotAllowed();
			}
		}
	}
	
	private void append(@NonNull Context ctx, @NonNull UploadSession session) throws IOException {
		long max = this.services.artifacts().blobStore().maxSize();
		try (InputStream input = ctx.bodyInputStream(); OutputStream output = Files.newOutputStream(session.file, StandardOpenOption.APPEND)) {
			byte[] buffer = new byte[64 * 1024];
			int read;
			while ((read = input.read(buffer)) != -1) {
				if (session.size + read > max) {
					throw HttpError.payloadTooLarge();
				}
				output.write(buffer, 0, read);
				session.size += read;
			}
		}
		session.lastUsed = Instant.now();
	}
	
	/**
	 * Records an uploaded blob of an image in the repository after checking it has the digest the client announced.<br>
	 */
	private void commitBlob(@NonNull RepositoryEntity repository, @Nullable Principal principal, @NonNull String image, @NonNull StoredBlob blob, @NonNull String digest) throws SqlException {
		try {
			this.services.artifacts().transaction(work -> {
				this.recordBlob(work, repository, principal, image, blob, digest);
				return null;
			});
		} catch (SqlException e) {
			// A concurrent upload of the same blob was committed first
			if (!SqlErrors.isUniqueViolation(e)) {
				throw e;
			}
		}
	}
	
	/**
	 * Records an uploaded blob of an image in the transaction after checking it has the digest the client announced,
	 * the caller may then reference it in a manifest of the image even if it may not read the whole repository.<br>
	 */
	private void recordBlob(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @Nullable Principal principal, @NonNull String image, @NonNull StoredBlob blob, @NonNull String digest) throws SqlException {
		if (!digest.equals("sha256:" + blob.sha256())) {
			// The stored blob is unreferenced and removed by the orphan sweep
			throw error(400, "DIGEST_INVALID", "The uploaded content has the digest sha256:" + blob.sha256() + ", not " + digest);
		}
		this.uploadProofs.put(uploadProofKey(repository, image, principal, digest), Instant.now());
		String path = blobPath(digest);
		if (this.services.artifacts().get(work, repository.name(), path) == null) {
			this.services.artifacts().put(work, repository.name(), path, blob, BLOB_CONTENT_TYPE, null, null, null, username(principal));
		}
	}
	
	/**
	 * Whether a manifest of the image references the blob.<br>
	 */
	private boolean referencedBy(@NonNull RepositoryEntity repository, @NonNull String image, @NonNull String digest) throws SqlException {
		for (PackageVersionEntity version : this.services.packages().versions(repository.name(), image)) {
			if (references(version, digest)) {
				return true;
			}
		}
		return false;
	}
	
	/**
	 * Whether the manifest of the version references the blob.<br>
	 */
	private static boolean references(@NonNull PackageVersionEntity version, @NonNull String digest) {
		for (JsonNode blob : Json.parseObject(version.metadata()).path("blobs")) {
			if (digest.equals(blob.asString())) {
				return true;
			}
		}
		return false;
	}
	
	private void created(@NonNull Context ctx, @NonNull String blobUrl, @NonNull String digest) {
		ctx.header("Location", blobUrl + digest);
		ctx.header("Docker-Content-Digest", digest);
		ctx.status(201).result("");
	}
	
	private void closeUpload(@NonNull String id, @NonNull UploadSession session) {
		this.uploads.remove(id);
		this.services.artifacts().blobStore().releaseTemporaryFile(session.file);
		try {
			Files.deleteIfExists(session.file);
		} catch (IOException ignored) {}
	}
	//endregion
	
	//region Remote repositories
	
	/**
	 * Resolves a manifest of a remote repository. A tag is resolved to a digest at the upstream, a manifest is fetched by digest, checked against the digest
	 * and cached with its version if the repository caches, the cached manifest of a digest is served without asking the upstream again.<br>
	 *
	 * @return The manifest, null if the upstream does not know it
	 * @throws HttpError 502 if the upstream manifest does not match its digest or is no supported manifest
	 */
	@Nullable
	private ResolvedManifest remoteManifest(@NonNull RepositoryEntity repository, @NonNull String image, @NonNull String reference, @Nullable String accept) throws Exception {
		RemoteConfigEntity remote = this.remoteConfig(repository);
		// Without an Accept header a registry may answer with a legacy schema 1 manifest, every supported type is accepted instead
		String acceptHeader = accept == null || accept.isBlank() ? String.join(", ", OCI_INDEX, OCI_MANIFEST, DOCKER_MANIFEST_LIST, DOCKER_MANIFEST) : accept;
		boolean byDigest = DIGEST.matcher(reference).matches();
		String digest = byDigest ? reference : this.remoteTag(repository, remote, image, reference, accept, acceptHeader);
		if (digest == null) {
			return null;
		}
		String path = manifestPath(image, digest);
		FileEntity cached = this.services.artifacts().get(repository.name(), path);
		if (cached != null) {
			if (!byDigest) {
				this.updateTag(repository, image, reference, digest);
			}
			return new ResolvedManifest(digest, cached.contentType(), new RemoteContent.RemoteFile(cached, true), null);
		}
		ProxyService.Response response = this.upstream.open(remote, "GET", image, "manifests/" + digest, null, Map.of("Accept", acceptHeader));
		if (response == null) {
			return null;
		}
		byte[] body;
		String contentType;
		try (response) {
			if (response.status() != 200) {
				return null;
			}
			body = response.body().readNBytes((int) MAX_MANIFEST_SIZE + 1);
			contentType = response.contentType();
		} catch (IOException e) {
			LOGGER.warn("Failed to read the manifest {} of {} from the upstream of {}: {}", digest, image, repository.name(), e.getMessage());
			return null;
		}
		if (body.length > MAX_MANIFEST_SIZE || !digest.equals(sha256(body))) {
			throw error(502, "MANIFEST_INVALID", "The upstream manifest " + digest + " of " + image + " does not match its digest");
		}
		JsonNode manifest;
		String mediaType;
		try {
			manifest = Json.parse(body);
			if (!manifest.isObject()) {
				throw error(400, "MANIFEST_INVALID", "not an object");
			}
			mediaType = mediaType(contentType, manifest);
		} catch (JacksonException | HttpError e) {
			throw error(502, "MANIFEST_INVALID", "The upstream manifest " + digest + " of " + image + " is no supported manifest");
		}
		if (!remote.cacheEnabled()) {
			return new ResolvedManifest(digest, mediaType, null, body);
		}
		ObjectNode metadata = manifestMetadata(manifest, mediaType);
		metadata.put("size", body.length);
		StoredBlob blob = this.services.artifacts().upload(body);
		RemoteContent.RemoteFile file = this.remoteContent.store(repository, path, blob, mediaType, new RemoteContent.CachedVersion(image, digest, Json.write(metadata), null));
		if (!byDigest && file.cached()) {
			this.updateTag(repository, image, reference, digest);
		}
		return new ResolvedManifest(digest, mediaType, file, null);
	}
	
	/**
	 * Resolves a tag of a remote repository to a digest. The digest is stored as metadata document and used until it is older than the time to live,
	 * then the upstream is asked again with a {@code HEAD} request, which Docker Hub does not count towards its pull limit.
	 * The stored digest is used while the upstream does not answer, as for the metadata of the other types.<br>
	 * A stored digest of a media type the client does not accept is resolved again with the {@code Accept} header of the client.<br>
	 *
	 * @return The digest, null if the tag is unknown
	 */
	@Nullable
	private String remoteTag(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String image, @NonNull String tag, @Nullable String accept, @NonNull String acceptHeader) throws Exception {
		String key = "tags/" + image + ":" + tag;
		RemoteMetadataEntity stored = this.services.repositories().remoteMetadata(repository.name(), key);
		ObjectNode entry = null;
		if (stored != null) {
			try {
				entry = Json.parseObject(stored.content());
			} catch (JacksonException ignored) {}
		}
		String storedDigest = entry == null ? null : Json.text(entry, "digest");
		Duration ttl = Duration.ofMinutes(this.services.config().remoteMetadataTtlMinutes());
		if (storedDigest != null && stored.fetchedAt().plus(ttl).isAfter(Instant.now()) && accepts(accept, Json.text(entry, "mediaType"))) {
			return storedDigest;
		}
		String digest = null;
		String mediaType = null;
		ProxyService.Response response = this.upstream.open(remote, "HEAD", image, "manifests/" + tag, null, Map.of("Accept", acceptHeader));
		boolean found = false;
		if (response != null) {
			try (response) {
				found = response.status() == 200;
				digest = found ? response.header("Docker-Content-Digest") : null;
				mediaType = found ? response.contentType() : null;
			}
		}
		if (found && (digest == null || !DIGEST.matcher(digest).matches())) {
			// A registry that sends no digest with the manifest, the digest is computed from the manifest
			digest = null;
			ProxyService.Response manifest = this.upstream.open(remote, "GET", image, "manifests/" + tag, null, Map.of("Accept", acceptHeader));
			if (manifest != null) {
				try (manifest) {
					byte[] body = manifest.status() == 200 ? manifest.body().readNBytes((int) MAX_MANIFEST_SIZE + 1) : null;
					if (body != null && body.length <= MAX_MANIFEST_SIZE) {
						digest = sha256(body);
						mediaType = manifest.contentType();
					}
				} catch (IOException e) {
					LOGGER.warn("Failed to read the manifest {}:{} from the upstream of {}: {}", image, tag, repository.name(), e.getMessage());
				}
			}
		}
		if (digest == null || !DIGEST.matcher(digest).matches()) {
			return storedDigest;
		}
		ObjectNode value = Json.object();
		value.put("digest", digest);
		if (mediaType != null) {
			value.put("mediaType", mediaType.split(";", 2)[0].strip().toLowerCase(Locale.ROOT));
		}
		this.services.repositories().storeRemoteMetadata(new RemoteMetadataEntity(repository.name(), key, Json.write(value), "application/json", remote.url(), null, null, Instant.now()));
		return digest;
	}
	
	/**
	 * Points the tag of a cached image to the digest it resolved to, so the web ui shows the tags of the cached images.<br>
	 */
	private void updateTag(@NonNull RepositoryEntity repository, @NonNull String image, @NonNull String tag, @NonNull String digest) throws SqlException {
		if (!digest.equals(this.services.packages().tags(repository.name(), image).get(tag)) && this.services.packages().get(repository.name(), image, digest) != null) {
			this.services.packages().setTag(repository.name(), image, tag, digest);
		}
	}
	
	/**
	 * Serves a blob of the upstream of a remote repository. With caching the blob is stored, checked against its digest and served from the cache,
	 * without caching, for a {@code HEAD} request and for a blob that is cached but not readable by the caller it is streamed,
	 * checked against its digest while it is sent.<br>
	 *
	 * @param cached Whether the blob is cached already, it is then streamed instead of being stored again
	 * @return true if the request was served, false if the upstream does not have the blob
	 * @throws HttpError 502 if the upstream blob does not match its digest
	 */
	private boolean remoteBlob(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String image, @NonNull String digest, boolean cached) throws Exception {
		boolean head = Requests.isHead(ctx);
		ProxyService.Response response = this.upstream.open(remote, head ? "HEAD" : "GET", image, "blobs/" + digest, null, Map.of());
		if (response == null) {
			return false;
		}
		if (response.status() != 200) {
			response.closeQuietly();
			return false;
		}
		ctx.header("Docker-Content-Digest", digest);
		if (head || cached || !remote.cacheEnabled()) {
			ctx.status(200).contentType(BLOB_CONTENT_TYPE);
			if (response.contentLength() >= 0) {
				ctx.header("Content-Length", String.valueOf(response.contentLength()));
			}
			if (head) {
				response.closeQuietly();
			} else {
				// A blob that does not match its digest aborts the response, ending it normally would look complete without Content-Length
				ctx.result(AbortedResponse.guard(ctx, new DigestCheckingInputStream(response.body(), digest)));
			}
			return true;
		}
		StoredBlob blob;
		try (response) {
			blob = this.services.artifacts().upload(response.body());
		} catch (IOException | HttpError e) {
			LOGGER.warn("Failed to cache the blob {} from the upstream of {}: {}", digest, repository.name(), e.getMessage());
			throw error(502, "BLOB_UNKNOWN", "The blob " + digest + " could not be fetched from the upstream");
		}
		if (!digest.equals("sha256:" + blob.sha256())) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			throw error(502, "DIGEST_INVALID", "The upstream blob " + digest + " does not match its digest");
		}
		RemoteContent.RemoteFile file = this.remoteContent.store(repository, blobPath(digest), blob, BLOB_CONTENT_TYPE, null);
		this.remoteContent.serve(ctx, file, BLOB_CONTENT_TYPE);
		return true;
	}
	
	/**
	 * Passes the tag list of a remote repository to the upstream, with the page size and the last tag of the client, the next page links the repository.<br>
	 *
	 * @return true if the upstream answered, false to list the cached tags instead
	 */
	private boolean remoteTagList(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String image) throws Exception {
		StringBuilder query = new StringBuilder();
		for (String parameter : List.of("n", "last")) {
			String value = ctx.queryParam(parameter);
			if (value != null) {
				query.append(query.isEmpty() ? "" : "&").append(parameter).append('=').append(java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8));
			}
		}
		ProxyService.Response response = this.upstream.open(this.remoteConfig(repository), "GET", image, "tags/list", query.toString(), Map.of("Accept", "application/json"));
		if (response == null) {
			return false;
		}
		JsonNode body;
		try (response) {
			if (response.status() != 200) {
				return false;
			}
			body = Json.parse(response.body().readNBytes(MAX_UPSTREAM_DOCUMENT));
		} catch (IOException | JacksonException e) {
			LOGGER.warn("Failed to read the tags of {} from the upstream of {}: {}", image, repository.name(), e.getMessage());
			return false;
		}
		ObjectNode root = Json.object();
		root.put("name", this.clientName(ctx, repository, image));
		ArrayNode list = root.putArray("tags");
		for (JsonNode tag : body.path("tags")) {
			if (tag.isString()) {
				list.add(tag.asString());
			}
		}
		String next = nextQuery(response.header("Link"));
		if (next != null) {
			ctx.header("Link", "<" + this.registryUrl(ctx, repository) + image + "/tags/list?" + next + ">; rel=\"next\"");
		}
		json(ctx, 200, root);
		return true;
	}
	
	/**
	 * Reads all tags of an image from the upstream, following the pages of the tag list.<br>
	 *
	 * @return The tags, null if the upstream does not answer or does not know the image
	 */
	@Nullable
	private SortedSet<String> upstreamTags(@NonNull RemoteConfigEntity remote, @NonNull String image) {
		SortedSet<String> tags = new TreeSet<>();
		String query = null;
		for (int page = 0; page < MAX_UPSTREAM_TAG_PAGES; page++) {
			ProxyService.Response response = this.upstream.open(remote, "GET", image, "tags/list", query, Map.of("Accept", "application/json"));
			if (response == null) {
				return page == 0 ? null : tags;
			}
			try (response) {
				if (response.status() != 200) {
					return page == 0 ? null : tags;
				}
				for (JsonNode tag : Json.parse(response.body().readNBytes(MAX_UPSTREAM_DOCUMENT)).path("tags")) {
					if (tag.isString()) {
						tags.add(tag.asString());
					}
				}
				query = nextQuery(response.header("Link"));
			} catch (IOException | JacksonException e) {
				return page == 0 ? null : tags;
			}
			if (query == null) {
				break;
			}
		}
		return tags;
	}
	
	/**
	 * A manifest found in a repository or at its upstream.<br>
	 *
	 * @param file The stored, cached or fetched file, null if the manifest was fetched without caching it
	 * @param content The manifest, set if it was fetched without caching it
	 */
	//region Signatures
	
	/**
	 * The signature status of a manifest, verified with the cosign public keys and Notation certificates the repository trusts.<br>
	 */
	@Override
	@NonNull
	public List<FileSignature> signatures(@NonNull RepositoryAccess access, @NonNull String packageName, @NonNull String version) throws Exception {
		if (this.services.signatures().policy(access.repository().name()) == SignatureService.Policy.OFF || !DIGEST.matcher(version).matches()
			|| !access.allowsVersion(AccessLevel.READ, packageName, version)) {
			return List.of();
		}
		return this.signatures.signatures(access, packageName, version);
	}
	
	@Override
	@NonNull
	public SignatureSummary verifySignatures(@NonNull RepositoryEntity repository) throws Exception {
		if (this.classOf(repository) != RepositoryClass.LOCAL || this.services.signatures().policy(repository.name()) == SignatureService.Policy.OFF) {
			return new SignatureSummary(0, 0);
		}
		return this.signatures.verifyAll(repository);
	}
	//endregion
	
	//region Uploads of the web ui and promotion
	
	/**
	 * Imports an image tarball of the web ui, written by {@code docker save} (an OCI image layout, or the older layout with a {@code manifest.json})
	 * or by any tool that writes an OCI image layout, as the image of the field {@code image} with the tags of the field {@code tags}.<br>
	 * <p>
	 *     The blobs of the tarball are stored while it is read, then its manifests are recorded like a push: the references are checked,
	 *     an existing tag is only moved if the repository allows redeploys. Without tags the tags of the tarball are used.
	 *     A tarball of the older layout has no manifest, an OCI image manifest is generated for its config and layers.
	 *     An index whose platform manifests are only partly in the tarball (a {@code docker save} of a multi-platform image) is replaced by an index of those that are.
	 * </p>
	 */
	@Override
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		RepositoryEntity repository = upload.repository();
		Upload.Part file = upload.requireFile("file");
		String image = upload.requireField("image").toLowerCase(Locale.ROOT);
		if (!isValidName(image)) {
			throw HttpError.badRequest("Invalid image name: " + image);
		}
		if (!upload.access().allows(AccessLevel.WRITE, image)) {
			throw upload.access().forbidden(AccessLevel.WRITE, image);
		}
		List<String> tags = new ArrayList<>();
		for (String tag : Objects.requireNonNullElse(upload.field("tags"), "").split("[\\s,]+")) {
			if (tag.isBlank()) {
				continue;
			}
			if (!TAG.matcher(tag).matches()) {
				throw HttpError.badRequest("Invalid tag: " + tag);
			}
			tags.add(tag);
		}
		
		ImageArchive archive = this.readArchive(repository, file);
		if (tags.isEmpty()) {
			tags.addAll(archive.tags());
		}
		Principal principal = upload.access().principal();
		Map<String, String> before = this.services.packages().tags(repository.name(), image);
		boolean existed = this.services.packages().get(repository.name(), image, archive.top()) != null;
		Map<String, StoredBlob> bodies = new HashMap<>();
		for (ImportedManifest manifest : archive.manifests()) {
			bodies.put(manifest.digest(), this.services.artifacts().upload(manifest.body()));
		}
		Lock lock = REFERENCE_LOCKS.get(repository.name()).readLock();
		lock.lock();
		try {
			// One transaction, a tarball that fails in the middle leaves no half imported image
			this.services.artifacts().transaction(work -> {
				for (Map.Entry<String, StoredBlob> blob : archive.blobs().entrySet()) {
					this.recordBlob(work, repository, principal, image, blob.getValue(), blob.getKey());
				}
				for (ImportedManifest manifest : archive.manifests()) {
					this.recordManifest(work, repository, image, null, principal, bodies.get(manifest.digest()), manifest.digest(), manifest.manifest(), manifest.mediaType());
				}
				ImportedManifest top = archive.manifests().getLast();
				for (String tag : tags) {
					this.pointTag(work, repository, image, tag, top.digest(), username(principal));
				}
				return null;
			});
		} catch (HttpError e) {
			throw HttpError.of(e.status(), e.getMessage());
		} finally {
			lock.unlock();
		}
		boolean created = !existed || tags.stream().anyMatch(tag -> !archive.top().equals(before.get(tag)));
		return new Upload.Result(image, archive.top(), List.of(manifestPath(image, archive.top())), created);
	}
	
	/**
	 * Reads an image tarball, every file of it is stored as a blob while the tarball is read once.<br>
	 */
	@NonNull
	private ImageArchive readArchive(@NonNull RepositoryEntity repository, Upload.@NonNull Part file) throws Exception {
		Map<String, StoredBlob> entries = new HashMap<>();
		// A compressed tarball is limited by its decompressed size, a small gzip file can expand to fill the disk of the blob store otherwise
		long limit = this.services.artifacts().blobStore().maxSize() * 2;
		long[] added = new long[1];
		try {
			this.services.artifacts().blobStore().withLocalFile(file.blob().sha256(), path -> {
				try (TarReader tar = new TarReader(PackageArchive.limited(PackageArchive.decompressed(path), limit,
					() -> HttpError.of(413, file.fileName() + " is larger than " + limit + " bytes when decompressed")))) {
					TarReader.Entry entry;
					while ((entry = tar.next()) != null) {
						if (entry.isFile()) {
							StoredBlob blob = this.services.artifacts().upload(tar.content());
							entries.put(entry.name(), blob);
							if (this.services.artifacts().get(repository.name(), blobPath("sha256:" + blob.sha256())) == null) {
								// The quota of the repository is checked against the running total, not only once every entry was stored
								added[0] += blob.size();
								this.services.artifacts().requireQuota(repository.name(), null, added[0]);
							}
						}
					}
				}
				return null;
			});
		} catch (IOException e) {
			throw HttpError.badRequest(file.fileName() + " is not a readable image tarball: " + e.getMessage());
		}
		if (entries.containsKey("index.json")) {
			return this.readLayout(entries);
		}
		if (entries.containsKey("manifest.json")) {
			return this.readDockerArchive(entries);
		}
		throw HttpError.badRequest(file.fileName() + " is no image tarball, it has neither an index.json nor a manifest.json, create it with docker save");
	}
	
	@NonNull
	private JsonNode readJson(@NonNull StoredBlob blob, @NonNull String name) throws IOException {
		if (blob.size() > MAX_MANIFEST_SIZE) {
			throw HttpError.badRequest(name + " of the tarball is larger than " + MAX_MANIFEST_SIZE + " bytes");
		}
		try {
			return Json.parse(this.services.artifacts().blobStore().read(blob.sha256()));
		} catch (JacksonException e) {
			throw HttpError.badRequest(name + " of the tarball is not valid json");
		}
	}
	
	/**
	 * Reads an OCI image layout: the image of {@code index.json} with the manifests and blobs below {@code blobs/sha256/}.<br>
	 */
	@NonNull
	private ImageArchive readLayout(@NonNull Map<String, StoredBlob> entries) throws Exception {
		JsonNode index = this.readJson(entries.get("index.json"), "index.json");
		Set<String> digests = new LinkedHashSet<>();
		List<String> tags = new ArrayList<>();
		for (JsonNode descriptor : index.path("manifests")) {
			String digest = Json.text(descriptor, "digest");
			if (digest != null) {
				digests.add(this.requireDigest(digest));
			}
			for (String annotation : List.of("org.opencontainers.image.ref.name", "io.containerd.image.name")) {
				String name = Json.text(descriptor.path("annotations"), annotation);
				String tag = name == null ? null : name.contains(":") && name.lastIndexOf(':') > name.lastIndexOf('/') ? name.substring(name.lastIndexOf(':') + 1) : name.contains("/") ? null : name;
				if (tag != null && TAG.matcher(tag).matches() && !tags.contains(tag)) {
					tags.add(tag);
				}
			}
		}
		if (digests.isEmpty()) {
			throw HttpError.badRequest("The index.json of the tarball lists no image");
		}
		if (digests.size() > 1) {
			throw HttpError.badRequest("The tarball contains " + digests.size() + " images, upload one image per tarball");
		}
		Map<String, StoredBlob> blobs = new LinkedHashMap<>();
		List<ImportedManifest> manifests = new ArrayList<>();
		String top = this.importManifest(entries, digests.iterator().next(), blobs, manifests, 0);
		if (top == null) {
			throw HttpError.badRequest("The image of the tarball is not complete, its manifest is missing");
		}
		return new ImageArchive(top, manifests, blobs, tags);
	}
	
	/**
	 * Collects a manifest of an image layout with what it references, the manifests of an index before the index.<br>
	 *
	 * @return The digest the manifest is recorded with, it differs for an index that references manifests the layout lacks, null if the layout lacks the manifest
	 */
	@Nullable
	private String importManifest(@NonNull Map<String, StoredBlob> entries, @NonNull String digest, @NonNull Map<String, StoredBlob> blobs, @NonNull List<ImportedManifest> manifests, int depth) throws Exception {
		StoredBlob blob = entries.get(blobPath(digest));
		if (blob == null || !digest.equals("sha256:" + blob.sha256())) {
			return null;
		}
		if (depth > 2) {
			throw HttpError.badRequest("The indexes of the tarball are nested too deeply");
		}
		byte[] body = this.services.artifacts().blobStore().read(blob.sha256());
		JsonNode manifest = this.readJson(blob, digest);
		String mediaType = mediaType(null, manifest);
		if (INDEX_TYPES.contains(mediaType)) {
			ArrayNode kept = Json.array();
			for (JsonNode child : manifest.path("manifests")) {
				String childDigest = this.importManifest(entries, this.requireDigest(Json.text(child, "digest", "")), blobs, manifests, depth + 1);
				if (childDigest != null) {
					kept.add(((ObjectNode) child.deepCopy()).put("digest", childDigest));
				}
			}
			if (kept.isEmpty()) {
				return null;
			}
			if (kept.size() != manifest.path("manifests").size() || !kept.equals(manifest.path("manifests"))) {
				// Only the platforms of the tarball are recorded, an index of the others would reference manifests that do not exist
				ObjectNode reduced = ((ObjectNode) manifest).deepCopy();
				reduced.set("manifests", kept);
				body = Json.write(reduced).getBytes(java.nio.charset.StandardCharsets.UTF_8);
				manifest = reduced;
				digest = sha256(body);
			}
		} else {
			for (String reference : referencedBlobs(manifest)) {
				StoredBlob referenced = entries.get(blobPath(this.requireDigest(reference)));
				if (referenced == null || !reference.equals("sha256:" + referenced.sha256())) {
					throw HttpError.badRequest("The blob " + reference + " of the image is missing from the tarball");
				}
				blobs.put(reference, referenced);
			}
		}
		String finalDigest = digest;
		if (manifests.stream().noneMatch(existing -> existing.digest().equals(finalDigest))) {
			manifests.add(new ImportedManifest(digest, mediaType, body, manifest));
		}
		return digest;
	}
	
	/**
	 * Reads a tarball of the older layout of {@code docker save}, its {@code manifest.json} names the config and the layer files of the image.<br>
	 * The layers of this layout are uncompressed tar files, they are referenced with the media type of uncompressed OCI layers.<br>
	 */
	@NonNull
	private ImageArchive readDockerArchive(@NonNull Map<String, StoredBlob> entries) throws Exception {
		JsonNode list = this.readJson(entries.get("manifest.json"), "manifest.json");
		Set<String> configs = new LinkedHashSet<>();
		List<String> tags = new ArrayList<>();
		JsonNode image = null;
		for (JsonNode entry : list) {
			String config = Json.text(entry, "Config");
			if (config != null) {
				configs.add(config);
				image = entry;
			}
			for (JsonNode repoTag : entry.path("RepoTags")) {
				String name = repoTag.asString();
				String tag = name.lastIndexOf(':') > name.lastIndexOf('/') ? name.substring(name.lastIndexOf(':') + 1) : null;
				if (tag != null && TAG.matcher(tag).matches() && !tags.contains(tag)) {
					tags.add(tag);
				}
			}
		}
		if (image == null) {
			throw HttpError.badRequest("The manifest.json of the tarball lists no image");
		}
		if (configs.size() > 1) {
			throw HttpError.badRequest("The tarball contains " + configs.size() + " images, upload one image per tarball");
		}
		Map<String, StoredBlob> blobs = new LinkedHashMap<>();
		ObjectNode manifest = Json.object();
		manifest.put("schemaVersion", 2);
		manifest.put("mediaType", OCI_MANIFEST);
		StoredBlob config = entries.get(Objects.requireNonNull(Json.text(image, "Config")));
		if (config == null) {
			throw HttpError.badRequest("The config " + Json.text(image, "Config") + " is missing from the tarball");
		}
		blobs.put("sha256:" + config.sha256(), config);
		manifest.putObject("config").put("mediaType", "application/vnd.oci.image.config.v1+json").put("digest", "sha256:" + config.sha256()).put("size", config.size());
		ArrayNode layers = manifest.putArray("layers");
		for (JsonNode layer : image.path("Layers")) {
			StoredBlob blob = entries.get(layer.asString());
			if (blob == null) {
				throw HttpError.badRequest("The layer " + layer.asString() + " is missing from the tarball");
			}
			blobs.put("sha256:" + blob.sha256(), blob);
			boolean gzip;
			try (InputStream input = this.services.artifacts().blobStore().open(blob.sha256())) {
				byte[] magic = input.readNBytes(2);
				gzip = magic.length == 2 && (magic[0] & 0xff) == 0x1f && (magic[1] & 0xff) == 0x8b;
			}
			layers.addObject().put("mediaType", gzip ? "application/vnd.oci.image.layer.v1.tar+gzip" : "application/vnd.oci.image.layer.v1.tar").put("digest", "sha256:" + blob.sha256()).put("size", blob.size());
		}
		byte[] body = Json.write(manifest).getBytes(java.nio.charset.StandardCharsets.UTF_8);
		String digest = sha256(body);
		return new ImageArchive(digest, List.of(new ImportedManifest(digest, OCI_MANIFEST, body, manifest)), blobs, tags);
	}
	
	/**
	 * Promotes manifests with the blobs they reference, an index with its platform manifests, and the tags of the source that point to them.<br>
	 * A version may also be given as a tag of the source. The blobs of a remote repository have to be cached, an image is cached once it was pulled through it.<br>
	 */
	@Override
	@NonNull
	protected List<PromotedVersion> plan(@NonNull Promotion promotion) throws Exception {
		RepositoryEntity source = promotion.source().repository();
		String image = Objects.requireNonNull(promotion.packageName());
		Map<String, PromotedVersion> plans = new LinkedHashMap<>();
		for (String reference : promotion.versions()) {
			String digest = DIGEST.matcher(reference).matches() ? reference : this.services.packages().tags(source.name(), image).get(reference);
			if (digest == null) {
				throw HttpError.notFound("No such manifest " + image + " " + reference + " in repository " + source.name());
			}
			this.planManifest(promotion, image, digest, plans, true, 0);
		}
		return List.copyOf(plans.values());
	}
	
	private void planManifest(@NonNull Promotion promotion, @NonNull String image, @NonNull String digest, @NonNull Map<String, PromotedVersion> plans, boolean top, int depth) throws Exception {
		if (plans.containsKey(digest) || depth > 2) {
			return;
		}
		RepositoryEntity source = promotion.source().repository();
		PromotedVersion plan = super.planPromotion(promotion, image, digest);
		ObjectNode metadata = Json.parseObject(plan.metadata());
		List<PromotedFile> files = new ArrayList<>(plan.files());
		if (INDEX_TYPES.contains(Json.text(metadata, "mediaType"))) {
			FileEntity file = this.services.artifacts().get(source.name(), manifestPath(image, digest));
			if (file == null) {
				throw HttpError.conflict("The manifest " + digest + " of " + image + " is not stored in repository " + source.name());
			}
			for (JsonNode child : Json.parse(this.services.artifacts().blobStore().read(file.sha256())).path("manifests")) {
				String childDigest = Json.text(child, "digest");
				if (childDigest != null && DIGEST.matcher(childDigest).matches()) {
					if (this.services.packages().get(source.name(), image, childDigest) == null) {
						throw HttpError.conflict("The manifest " + childDigest + " of the index " + digest + " is not stored in repository " + source.name()
							+ (promotion.sourceKind() == RepositoryClass.REMOTE ? ", pull the image of every platform through it first" : ""));
					}
					this.planManifest(promotion, image, childDigest, plans, false, depth + 1);
				}
			}
		}
		for (JsonNode blob : metadata.path("blobs")) {
			FileEntity file = this.services.artifacts().get(source.name(), blobPath(blob.asString()));
			if (file == null) {
				throw HttpError.conflict("The blob " + blob.asString() + " of " + image + " is not stored in repository " + source.name()
					+ (promotion.sourceKind() == RepositoryClass.REMOTE ? ", pull the image through it first" : ""));
			}
			files.add(new PromotedFile(file.path(), ArtifactService.blobOf(file), file.contentType(), null, null, null, file, false));
		}
		Map<String, String> tags = new LinkedHashMap<>();
		Map<String, String> sourceTags = this.services.packages().tags(source.name(), image);
		if (top) {
			sourceTags.forEach((tag, target) -> {
				if (target.equals(digest)) {
					tags.put(tag, target);
				}
			});
		}
		plans.put(digest, plan.withFiles(files).withTags(tags));
		// The signatures, attestations and SBOMs of a manifest are promoted with it, a target that requires signatures would refuse the image otherwise
		for (PackageVersionEntity referrer : this.services.packages().versions(source.name(), image)) {
			if (digest.equals(Json.text(Json.parseObject(referrer.metadata()), "subject"))) {
				this.planManifest(promotion, image, referrer.version(), plans, false, depth);
			}
		}
		String signatureTag = CosignVerifier.signatureTag(digest);
		String signature = sourceTags.get(signatureTag);
		if (signature != null && this.services.packages().get(source.name(), image, signature) != null) {
			this.planManifest(promotion, image, signature, plans, false, depth);
			PromotedVersion signaturePlan = plans.get(signature);
			Map<String, String> signatureTags = new LinkedHashMap<>(signaturePlan.tags());
			signatureTags.put(signatureTag, signature);
			plans.put(signature, signaturePlan.withTags(signatureTags));
		}
	}
	
	/**
	 * Points the tags of the source to the promoted manifest, an existing tag of another manifest is only moved if the target allows redeploys
	 * or the tag matches one of its mutable tag patterns.<br>
	 */
	@Override
	protected boolean promoteTags(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		RepositoryEntity target = promotion.target().repository();
		String image = Objects.requireNonNull(plan.packageName());
		boolean changed = false;
		for (String tag : plan.tags().keySet()) {
			try {
				changed |= this.pointTag(work, target, image, tag, Objects.requireNonNull(plan.version()), promotion.username());
			} catch (HttpError e) {
				throw HttpError.conflict(e.getMessage());
			}
		}
		return changed;
	}
	
	/**
	 * Promotes while no blob of the target can be collected, like a push of a manifest.<br>
	 */
	@Override
	public Promotion.@NonNull Result promote(@NonNull Promotion promotion) throws Exception {
		Lock lock = REFERENCE_LOCKS.get(promotion.target().repository().name()).readLock();
		lock.lock();
		try {
			return super.promote(promotion);
		} finally {
			lock.unlock();
		}
	}
	
	/**
	 * A manifest of an imported tarball.<br>
	 */
	private record ImportedManifest(@NonNull String digest, @NonNull String mediaType, byte @NonNull [] body, @NonNull JsonNode manifest) {}
	
	/**
	 * The content of an image tarball.<br>
	 *
	 * @param top The digest of the image, the last of the manifests
	 * @param manifests The manifests, those of an index before the index
	 * @param blobs The configs and layers by digest
	 * @param tags The tags the tarball names for the image
	 */
	private record ImageArchive(@NonNull String top, @NonNull List<ImportedManifest> manifests, @NonNull Map<String, StoredBlob> blobs, @NonNull List<String> tags) {}
	//endregion
	
	record ResolvedManifest(@NonNull String digest, @NonNull String mediaType, RemoteContent.@Nullable RemoteFile file, byte @Nullable [] content) {}
	//endregion
	
	/**
	 * Passes an upstream blob through and checks it against its digest, the last chunk is only released once the digest matched,
	 * so a client never receives a complete blob with another content, the response is aborted instead, see {@link AbortedResponse#guard}.<br>
	 */
	private static final class DigestCheckingInputStream extends InputStream {
		
		private final InputStream input;
		private final MessageDigest digest;
		private final String expected;
		private byte[] ready = new byte[0];
		private int position;
		private byte @Nullable [] pending;
		private boolean ended;
		
		private DigestCheckingInputStream(@NonNull InputStream input, @NonNull String expected) {
			this.input = input;
			this.expected = expected;
			try {
				this.digest = MessageDigest.getInstance("SHA-256");
			} catch (NoSuchAlgorithmException e) {
				throw new IllegalStateException(e);
			}
		}
		
		/**
		 * Reads ahead until a chunk can be released, the chunk read last is held back until the next one or the end arrived.<br>
		 *
		 * @return false at the end of the verified content
		 */
		private boolean fill() throws IOException {
			byte[] buffer = new byte[64 * 1024];
			while (this.position >= this.ready.length) {
				if (this.ended) {
					return false;
				}
				int read = this.input.read(buffer);
				if (read == 0) {
					continue;
				}
				if (read < 0) {
					this.ended = true;
					String actual = "sha256:" + HexFormat.of().formatHex(this.digest.digest());
					if (!actual.equals(this.expected)) {
						throw new IOException("The upstream blob " + this.expected + " does not match its digest, it has " + actual);
					}
				} else {
					this.digest.update(buffer, 0, read);
				}
				if (this.pending != null) {
					this.ready = this.pending;
					this.position = 0;
				}
				this.pending = read > 0 ? Arrays.copyOf(buffer, read) : null;
			}
			return true;
		}
		
		@Override
		public int read() throws IOException {
			return this.fill() ? this.ready[this.position++] & 0xff : -1;
		}
		
		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			if (length == 0) {
				return 0;
			}
			if (!this.fill()) {
				return -1;
			}
			int count = Math.min(length, this.ready.length - this.position);
			System.arraycopy(this.ready, this.position, buffer, offset, count);
			this.position += count;
			return count;
		}
		
		@Override
		public void close() throws IOException {
			this.input.close();
		}
	}
	
	/**
	 * Removes abandoned uploads, their temporary file is deleted by the blob store maintenance at the same age.<br>
	 */
	private void pruneUploads() {
		Instant threshold = Instant.now().minus(UPLOAD_MAX_AGE);
		this.uploads.entrySet().removeIf(entry -> {
			boolean abandoned = entry.getValue().lastUsed.isBefore(threshold) || !Files.exists(entry.getValue().file);
			if (abandoned) {
				this.services.artifacts().blobStore().releaseTemporaryFile(entry.getValue().file);
			}
			return abandoned;
		});
	}
	
	/**
	 * A chunked blob upload, the received bytes are appended to a temporary file.<br>
	 */
	private static final class UploadSession {
		
		private final String repository;
		private final String image;
		private final @Nullable String username;
		private final Path file;
		private long size;
		private volatile Instant lastUsed = Instant.now();
		
		private UploadSession(@NonNull String repository, @NonNull String image, @Nullable String username, @NonNull Path file) {
			this.repository = repository;
			this.image = image;
			this.username = username;
			this.file = file;
		}
	}
}
