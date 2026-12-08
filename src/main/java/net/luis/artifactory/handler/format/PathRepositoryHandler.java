package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import io.javalin.http.HttpStatus;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Base handler of path based repositories (Maven and generic) supporting GET, HEAD, PUT and DELETE of arbitrary paths.<br>
 */
public abstract class PathRepositoryHandler extends FormatHandler {
	
	private static final DateTimeFormatter LISTING_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneOffset.UTC);
	protected static final List<String> CHECKSUM_EXTENSIONS = List.of("sha1", "md5", "sha256", "sha512");
	
	protected PathRepositoryHandler(@NonNull Services services) {
		super(services);
	}
	
	protected static void serveGenerated(@NonNull Context ctx, @NonNull String path, @NonNull String content, @NonNull String contentType) {
		byte[] data = content.getBytes(StandardCharsets.UTF_8);
		String checksum = checksumExtension(path);
		if (checksum != null) {
			data = digestHex(checksum, data).getBytes(StandardCharsets.UTF_8);
			contentType = "text/plain";
		}
		ctx.status(200).contentType(contentType).header("Content-Length", String.valueOf(data.length));
		if (!Requests.isHead(ctx)) {
			ctx.result(data);
		}
	}
	
	@NonNull
	private static String encodeSegment(@NonNull String name) {
		boolean dir = name.endsWith("/");
		String bare = dir ? name.substring(0, name.length() - 1) : name;
		return java.net.URLEncoder.encode(bare, StandardCharsets.UTF_8).replace("+", "%20") + (dir ? "/" : "");
	}
	
	@NonNull
	private static String readChecksum(@NonNull Context ctx) throws IOException {
		try (InputStream input = ctx.bodyInputStream()) {
			byte[] data = input.readNBytes(1024);
			String value = new String(data, StandardCharsets.UTF_8).strip();
			int space = value.indexOf(' ');
			return space < 0 ? value : value.substring(0, space);
		}
	}
	
	@Nullable
	protected static String checksumExtension(@NonNull String path) {
		int dot = path.lastIndexOf('.');
		if (dot < 0) {
			return null;
		}
		String extension = path.substring(dot + 1).toLowerCase(Locale.ROOT);
		return CHECKSUM_EXTENSIONS.contains(extension) ? extension : null;
	}
	
	@NonNull
	protected static String stripExtension(@NonNull String path) {
		return path.substring(0, path.lastIndexOf('.'));
	}
	
	@NonNull
	protected static String fileName(@NonNull String path) {
		return path.substring(path.lastIndexOf('/') + 1);
	}
	
	@NonNull
	protected static String digest(@NonNull FileEntity file, @NonNull String algorithm) {
		return switch (algorithm) {
			case "sha1" -> file.sha1();
			case "md5" -> file.md5();
			case "sha256" -> file.sha256();
			case "sha512" -> file.sha512();
			default -> throw new IllegalArgumentException("Unknown checksum " + algorithm);
		};
	}
	
	@NonNull
	protected static String digestHex(@NonNull String algorithm, byte @NonNull [] data) {
		String name = switch (algorithm) {
			case "sha1" -> "SHA-1";
			case "md5" -> "MD5";
			case "sha256" -> "SHA-256";
			case "sha512" -> "SHA-512";
			default -> throw new IllegalArgumentException("Unknown checksum " + algorithm);
		};
		try {
			return HexFormat.of().formatHex(java.security.MessageDigest.getInstance(name).digest(data));
		} catch (java.security.NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
	
	@NonNull
	protected static FileEntity fakeFile(@NonNull RepositoryEntity repository, @NonNull StoredBlob blob) {
		return new FileEntity(repository.name(), "", null, null, blob.size(), blob.sha256(), blob.sha1(), blob.md5(), blob.sha512(), "", null, java.time.Instant.now(), null);
	}
	
	@NonNull
	public static String contentType(@NonNull String path) {
		String name = fileName(path).toLowerCase(Locale.ROOT);
		if (checksumExtension(name) != null || name.endsWith(".asc") || name.endsWith(".txt")) {
			return "text/plain";
		}
		int dot = name.lastIndexOf('.');
		String extension = dot < 0 ? "" : name.substring(dot + 1);
		return switch (extension) {
			case "jar", "war", "ear", "aar" -> "application/java-archive";
			case "pom", "xml" -> "application/xml";
			case "module", "json" -> "application/json";
			case "zip" -> "application/zip";
			case "gz", "tgz" -> "application/gzip";
			case "html", "htm" -> "text/html";
			default -> "application/octet-stream";
		};
	}
	
	@Override
	public void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String rawPath) throws Exception {
		List<String> segments = Requests.decodedSegments(rawPath);
		for (String segment : segments) {
			// An encoded slash would hide a ".." segment from this check
			if (".".equals(segment) || "..".equals(segment) || segment.contains("\\") || segment.contains("/")) {
				throw HttpError.badRequest("Invalid path");
			}
		}
		String path = String.join("/", segments);
		boolean directory = rawPath.isEmpty() || rawPath.endsWith("/");
		
		switch (Requests.method(ctx)) {
			case "GET", "HEAD" -> this.get(ctx, repository, path, directory);
			case "PUT", "POST" -> {
				if (path.isEmpty() || directory) {
					throw HttpError.badRequest("Can not upload to a directory");
				}
				this.put(ctx, repository, path);
			}
			case "DELETE" -> this.delete(ctx, repository, path);
			default -> throw HttpError.methodNotAllowed();
		}
	}
	
	/**
	 * Serves a file or a directory listing.<br>
	 * A caller restricted to a part of the repository reads the paths its patterns match, and the folders below which they may match something
	 * are listed with only the readable content. A virtual repository serves a path from the members that allow it as well.<br>
	 */
	protected void get(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path, boolean directory) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.READ);
		RepositoryClass kind = this.services.repositories().classOf(repository.name());
		
		if (!directory && !path.isEmpty()) {
			if (access.allows(AccessLevel.READ, path)) {
				if (kind == RepositoryClass.VIRTUAL) {
					List<RepositoryAccess> members = this.members(repository, access.principal()).stream().filter(member -> member.allows(AccessLevel.READ, path)).toList();
					if (this.serveMerged(ctx, repository, members, path)) {
						return;
					}
					for (RepositoryAccess member : members) {
						if (this.serveFrom(ctx, member, this.services.repositories().classOf(member.repository().name()), path)) {
							return;
						}
					}
				} else if (this.serveFrom(ctx, access, kind, path)) {
					return;
				}
			} else if (!access.allowsBelow(AccessLevel.READ, path + "/")) {
				throw access.forbidden(AccessLevel.READ, path);
			}
		}
		
		if (!this.listDirectory(ctx, repository, kind, path, access)) {
			throw HttpError.notFound();
		}
	}
	
	/**
	 * Resolves a file of a local or remote repository: a stored file, generated content and checksum sidecars of a local repository,
	 * or the cached or upstream copy of a remote repository.<br>
	 *
	 * @return true if the request was served
	 */
	private boolean serveFrom(@NonNull Context ctx, @NonNull RepositoryAccess access, @NonNull RepositoryClass kind, @NonNull String path) throws Exception {
		RepositoryEntity repository = access.repository();
		return switch (kind) {
			case LOCAL -> this.serveLocal(ctx, repository, path) || this.serveComputed(ctx, access, path) || this.serveChecksum(ctx, repository, path);
			case REMOTE -> this.serveRemote(ctx, repository, path);
			case VIRTUAL -> false;
		};
	}
	
	private boolean serveLocal(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path) throws Exception {
		FileEntity file = this.services.artifacts().get(repository.name(), path);
		if (file == null) {
			return false;
		}
		this.beforeServe(repository, file);
		this.services.artifacts().serve(ctx, file);
		return true;
	}
	
	/**
	 * Called before a stored file of a local repository is served, nothing by default.<br>
	 *
	 * @throws HttpError If the file may not be served, e.g. because the repository requires a valid signature and the file has none
	 */
	protected void beforeServe(@NonNull RepositoryEntity repository, @NonNull FileEntity file) throws Exception {}
	
	/**
	 * Answers a checksum sidecar ({@code file.sha1}) that was not uploaded with the digest of the stored file, if the format uses sidecars.<br>
	 */
	private boolean serveChecksum(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path) throws Exception {
		String checksum = this.checksumSidecars() ? checksumExtension(path) : null;
		if (checksum == null) {
			return false;
		}
		FileEntity base = this.services.artifacts().get(repository.name(), stripExtension(path));
		if (base == null) {
			return false;
		}
		text(ctx, 200, digest(base, checksum));
		return true;
	}
	
	private boolean serveRemote(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path) throws Exception {
		RemoteConfigEntity remote = this.services.repositories().remoteConfig(repository.name());
		URI uri = remote == null ? null : ProxyService.resolve(remote, path);
		if (remote == null || !remote.cacheEnabled()) {
			// Files cached while caching was enabled are still served
			if (this.serveLocal(ctx, repository, path)) {
				return true;
			}
			return uri != null && this.remoteContent.stream(ctx, remote, path, uri, contentType(path));
		}
		RemoteContent.RemoteFile file = uri == null ? null : this.remoteContent.cached(repository, remote, path, uri, this.isVolatile(path), contentType(path));
		if (file == null) {
			return false;
		}
		this.remoteContent.serve(ctx, file, file.file().contentType());
		return true;
	}
	
	/**
	 * Reads a small file of a member of a virtual repository, e.g. metadata that is merged across the members.<br>
	 * Only remote members are read here, generated content of a local member is produced by the format handler itself.<br>
	 * A {@linkplain #isVolatile volatile} path is fetched again once its cached copy is older than the configured time to live.<br>
	 *
	 * @return The content, null if the file does not exist or is larger than the limit
	 */
	protected byte @Nullable [] readRemote(@NonNull RepositoryEntity repository, @NonNull String path, int limit) throws Exception {
		RemoteConfigEntity remote = this.services.repositories().remoteConfig(repository.name());
		URI uri = remote == null ? null : ProxyService.resolve(remote, path);
		if (uri == null) {
			return null;
		}
		return this.remoteContent.read(repository, remote, path, uri, this.isVolatile(path), limit);
	}
	
	/**
	 * Serves files that are not stored but computed from the stored files of a local repository, like Maven metadata.<br>
	 * The caller may read the requested path, generated content that lists other files only lists those the access allows.<br>
	 *
	 * @return true if the request was handled
	 */
	protected boolean serveComputed(@NonNull Context ctx, @NonNull RepositoryAccess access, @NonNull String path) throws Exception {
		return false;
	}
	
	/**
	 * Serves files of a virtual repository that are merged from all members instead of taken from the first member, like Maven metadata.<br>
	 *
	 * @param members The members that allow the caller to read the path
	 * @return true if the request was handled
	 */
	protected boolean serveMerged(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull List<RepositoryAccess> members, @NonNull String path) throws Exception {
		return false;
	}
	
	/**
	 * Whether the format uses checksum sidecars: a {@code file.sha1} is answered with the digest of {@code file}
	 * and an uploaded sidecar is verified against the stored file instead of being stored.<br>
	 */
	protected boolean checksumSidecars() {
		return false;
	}
	
	/**
	 * Whether the content at the path can change upstream, a remote repository fetches it again once its cached copy expired.<br>
	 */
	protected boolean isVolatile(@NonNull String path) {
		return false;
	}
	
	/**
	 * Lists the direct content of a directory of a repository, only the readable content if the access is restricted.<br>
	 */
	private ArtifactService.@NonNull DirectoryListing listing(@NonNull RepositoryAccess access, @NonNull RepositoryAccess outer, @NonNull String prefix) throws SqlException {
		if (access.allows(AccessLevel.READ) && outer.allows(AccessLevel.READ)) {
			return this.services.artifacts().listDirectory(access.repository().name(), prefix);
		}
		return this.services.artifacts().listDirectory(access.repository().name(), prefix, file -> access.allowsFile(AccessLevel.READ, file) && outer.allowsFile(AccessLevel.READ, file));
	}
	
	private boolean listDirectory(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @NonNull String path, @NonNull RepositoryAccess access) throws Exception {
		String prefix = path.isEmpty() ? "" : path + "/";
		ArtifactService.DirectoryListing listing;
		if (kind == RepositoryClass.VIRTUAL) {
			// Aggregate the (locally stored) content of all members, the first member wins on a path collision
			SortedSet<String> directories = new TreeSet<>();
			Map<String, FileEntity> byPath = new LinkedHashMap<>();
			for (RepositoryAccess member : this.members(repository, access.principal())) {
				ArtifactService.DirectoryListing memberListing = this.listing(member, access, prefix);
				directories.addAll(memberListing.directories());
				for (FileEntity file : memberListing.files()) {
					byPath.putIfAbsent(file.path(), file);
				}
			}
			listing = new ArtifactService.DirectoryListing(directories, new ArrayList<>(byPath.values()));
		} else {
			listing = this.listing(access, access, prefix);
		}
		if (listing.isEmpty() && !path.isEmpty()) {
			return false;
		}
		// The links of the listing are relative, they only resolve below the directory if its url ends with a slash
		String rawPath = Requests.rawPath(ctx);
		if (!rawPath.endsWith("/")) {
			String query = ctx.queryString();
			ctx.redirect(rawPath.substring(rawPath.lastIndexOf('/') + 1) + "/" + (query == null ? "" : "?" + query), HttpStatus.MOVED_PERMANENTLY);
			return true;
		}
		
		Map<String, FileEntity> entries = new TreeMap<>();
		listing.directories().forEach(directory -> entries.put(directory, null));
		for (FileEntity file : listing.files()) {
			entries.put(file.path().substring(prefix.length()), file);
		}
		
		StringBuilder html = new StringBuilder();
		String title = "/" + this.type().id() + "/" + repository.name() + "/" + prefix;
		html.append("<!DOCTYPE html>\n<html>\n<head><meta charset=\"utf-8\"><title>").append(Requests.escapeHtml(title)).append("</title></head>\n<body>\n");
		html.append("<h1>").append(Requests.escapeHtml(title)).append("</h1>\n<pre>\n");
		if (!path.isEmpty()) {
			html.append("<a href=\"../\">../</a>\n");
		}
		for (Map.Entry<String, FileEntity> entry : entries.entrySet()) {
			String name = entry.getKey();
			html.append("<a href=\"").append(Requests.escapeHtml(encodeSegment(name))).append("\">").append(Requests.escapeHtml(name)).append("</a>");
			FileEntity file = entry.getValue();
			if (file != null) {
				html.append(" ".repeat(Math.max(1, 60 - name.length()))).append(LISTING_TIME.format(file.createdAt())).append("  ").append(file.size());
			}
			html.append("\n");
		}
		html.append("</pre>\n</body>\n</html>\n");
		Requests.html(ctx, 200, html.toString());
		return true;
	}
	
	protected void put(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path) throws Exception {
		Principal principal = this.authorize(ctx, repository, AccessLevel.WRITE, path);
		if (this.services.repositories().classOf(repository.name()) != RepositoryClass.LOCAL) {
			throw HttpError.of(405, "Can not publish to a remote or virtual repository, they are read only");
		}
		
		if (this.consumeComputedUpload(ctx, repository, path)) {
			return;
		}
		
		String checksum = this.checksumSidecars() ? checksumExtension(path) : null;
		if (checksum != null) {
			FileEntity base = this.services.artifacts().get(repository.name(), stripExtension(path));
			if (base != null) {
				String declared = readChecksum(ctx);
				if (!declared.equalsIgnoreCase(digest(base, checksum))) {
					throw HttpError.badRequest("Declared digest does not match uploaded content");
				}
				ctx.status(201);
				return;
			}
		}
		
		// A declared size beyond the storage quota is rejected before the body is read, the stored size is checked again when the file is recorded
		this.services.artifacts().requireQuota(repository.name(), path, ctx.req().getContentLengthLong());
		StoredBlob blob;
		try (InputStream input = ctx.bodyInputStream()) {
			blob = this.services.artifacts().upload(input);
		}
		this.verifyDeclaredChecksums(ctx, repository, blob);
		
		boolean immutable = !repository.allowRedeploy() && !this.isMutable(path);
		try {
			this.store(repository, path, blob, username(principal), immutable);
		} catch (HttpError | SqlException e) {
			this.services.artifacts().releaseBlobs(List.of(fakeFile(repository, blob)));
			// A concurrent upload to the same path committed first
			if (immutable && SqlErrors.isUniqueViolation(e)) {
				throw HttpError.conflict(this.conflictMessage(path));
			}
			throw e;
		}
		ctx.status(201);
	}
	
	/**
	 * Checks an immutable path inside the transaction of a store, so concurrent uploads of different content can not both succeed.<br>
	 *
	 * @return true if the identical file is already stored and nothing has to be written
	 * @throws HttpError 409 if a file with different content is stored at the path
	 */
	protected boolean alreadyStored(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String path, @NonNull StoredBlob blob, boolean immutable) throws SqlException {
		if (!immutable) {
			return false;
		}
		FileEntity existing = this.services.artifacts().get(work, repository.name(), path);
		if (existing == null) {
			return false;
		}
		if (existing.sha256().equals(blob.sha256())) {
			return true;
		}
		throw HttpError.conflict(this.conflictMessage(path));
	}
	
	/**
	 * Checks the {@code X-Checksum-*} headers which are sent by some clients (e.g. JFrog CLI).<br>
	 */
	private void verifyDeclaredChecksums(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull StoredBlob blob) throws Exception {
		Map<String, String> headers = Map.of("X-Checksum-Sha1", "sha1", "X-Checksum-Sha256", "sha256", "X-Checksum-Md5", "md5");
		for (Map.Entry<String, String> entry : headers.entrySet()) {
			String declared = ctx.header(entry.getKey());
			if (declared != null && !declared.isBlank() && !declared.strip().equalsIgnoreCase(blob.digest(entry.getValue()))) {
				this.services.artifacts().releaseBlobs(List.of(fakeFile(repository, blob)));
				throw HttpError.badRequest("Declared digest does not match uploaded content");
			}
		}
	}
	
	/**
	 * Records the uploaded file, an immutable path is checked with {@link #alreadyStored} in the same transaction.<br>
	 */
	protected void store(@NonNull RepositoryEntity repository, @NonNull String path, @NonNull StoredBlob blob, @Nullable String username, boolean immutable) throws Exception {
		this.services.artifacts().transaction(work -> {
			if (!this.alreadyStored(work, repository, path, blob, immutable)) {
				this.record(work, repository, path, blob, contentType(path), null, null, null, username, immutable);
			}
			return null;
		});
	}
	
	/**
	 * Records an uploaded file. An immutable path was found empty by {@link #alreadyStored} in the same transaction, it is inserted without
	 * a replace so a file committed concurrently in between makes the insert fail instead of being overwritten.<br>
	 */
	protected void record(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version, @Nullable String metadata, @Nullable String username, boolean immutable) throws SqlException {
		if (immutable) {
			this.services.artifacts().insert(work, repository.name(), path, blob, contentType, packageName, version, metadata, username);
		} else {
			this.services.artifacts().put(work, repository.name(), path, blob, contentType, packageName, version, metadata, username);
		}
	}
	
	protected boolean consumeComputedUpload(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path) throws Exception {
		return false;
	}
	
	protected boolean isMutable(@NonNull String path) {
		return false;
	}
	
	@NonNull
	protected String conflictMessage(@NonNull String path) {
		return "File " + path + " already exists; redeploy is not allowed";
	}
	
	/**
	 * Deletes a file or all files below a folder.<br>
	 * A caller restricted to a part of the repository deletes the matching files of a folder and keeps the others,
	 * so a folder delete never fails because of files the caller may not even see.<br>
	 */
	protected void delete(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path) throws Exception {
		RepositoryAccess access = this.authorizeAny(ctx, repository, AccessLevel.DELETE);
		// A remote repository only deletes its cached copies, e.g. to drop a wrong artifact, they are fetched again on the next request
		if (this.services.repositories().classOf(repository.name()) == RepositoryClass.VIRTUAL) {
			throw HttpError.of(405, "Can not delete from a virtual repository, delete from its members instead");
		}
		if (path.isEmpty()) {
			throw HttpError.badRequest("Refusing to delete the repository root, delete the repository instead");
		}
		if (!access.allows(AccessLevel.DELETE, path) && !access.allowsBelow(AccessLevel.DELETE, path + "/")) {
			throw access.forbidden(AccessLevel.DELETE, path);
		}
		
		this.services.artifacts().transaction(work -> {
			List<FileEntity> deleted = new ArrayList<>();
			FileEntity file = this.services.artifacts().get(work, repository.name(), path);
			if (file != null) {
				access.requireFound(AccessLevel.DELETE, path, HttpError::notFound);
				this.services.artifacts().delete(work, repository.name(), path);
				deleted.add(file);
			} else if (access.allows(AccessLevel.DELETE)) {
				deleted.addAll(this.services.artifacts().deletePrefix(work, repository.name(), path + "/"));
			} else {
				for (FileEntity below : this.services.artifacts().list(repository.name(), path + "/")) {
					if (below.path().startsWith(path + "/") && access.allowsFile(AccessLevel.DELETE, below) && this.services.artifacts().delete(work, repository.name(), below.path())) {
						deleted.add(below);
					}
				}
			}
			if (deleted.isEmpty()) {
				throw HttpError.notFound();
			}
			this.afterDelete(work, repository, deleted);
			return null;
		});
		ctx.status(204);
	}
	
	/**
	 * Splits a path of an upload or a promotion into its segments, rejecting what the protocol rejects in a url.<br>
	 *
	 * @return The path without leading and trailing slashes
	 * @throws HttpError 400 if a segment is empty, {@code .}, {@code ..} or contains a backslash
	 */
	@NonNull
	protected static String requireValidPath(@Nullable String path) {
		String trimmed = path == null ? "" : path.strip();
		while (trimmed.startsWith("/")) {
			trimmed = trimmed.substring(1);
		}
		while (trimmed.endsWith("/")) {
			trimmed = trimmed.substring(0, trimmed.length() - 1);
		}
		if (trimmed.isEmpty()) {
			throw HttpError.badRequest("Missing path");
		}
		for (String segment : trimmed.split("/", -1)) {
			if (segment.isEmpty() || ".".equals(segment) || "..".equals(segment) || segment.contains("\\")) {
				throw HttpError.badRequest("Invalid path: " + path);
			}
		}
		return trimmed;
	}
	
	/**
	 * Stores an uploaded file of the web ui like a {@code PUT} of the path: the caller needs the level on the path,
	 * a released file is immutable and a file at a reserved path (a checksum sidecar, generated metadata) is rejected.<br>
	 *
	 * @return Whether the file was stored, false if the identical file is already stored at the path
	 */
	protected boolean storeUpload(@NonNull Upload upload, @NonNull String path, @NonNull StoredBlob blob) throws Exception {
		RepositoryEntity repository = upload.repository();
		if (!upload.access().allows(AccessLevel.WRITE, path)) {
			throw upload.access().forbidden(AccessLevel.WRITE, path);
		}
		if ((this.checksumSidecars() && checksumExtension(path) != null) || this.isReservedUpload(path)) {
			throw HttpError.badRequest("The server generates " + fileName(path) + ", it can not be uploaded");
		}
		boolean immutable = !repository.allowRedeploy() && !this.isMutable(path);
		FileEntity existing = this.services.artifacts().get(repository.name(), path);
		if (existing != null && existing.sha256().equals(blob.sha256())) {
			return false;
		}
		if (existing != null && immutable) {
			throw HttpError.conflict(this.conflictMessage(path));
		}
		try {
			this.store(repository, path, blob, upload.username(), immutable);
		} catch (SqlException e) {
			if (immutable && SqlErrors.isUniqueViolation(e)) {
				throw HttpError.conflict(this.conflictMessage(path));
			}
			throw e;
		}
		return true;
	}
	
	/**
	 * Whether the server generates the file at the path, so it is not accepted as an upload of the web ui.<br>
	 */
	protected boolean isReservedUpload(@NonNull String path) {
		return false;
	}
	
	@Override
	protected boolean mayReplace(@NonNull RepositoryEntity target, @NonNull String path) {
		return target.allowRedeploy() || this.isMutable(path);
	}
	
	@Override
	protected void removePromoted(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		RepositoryEntity source = promotion.source().repository();
		List<FileEntity> deleted = new ArrayList<>();
		for (PromotedFile file : plan.files()) {
			if (file.source() != null && this.services.artifacts().delete(work, source.name(), file.source().path())) {
				deleted.add(file.source());
			}
		}
		this.afterDelete(work, source, deleted);
	}
	
	/**
	 * Called inside the transaction of a delete, after the files were deleted.<br>
	 */
	protected void afterDelete(@NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull List<FileEntity> deleted) throws SqlException {}
}
