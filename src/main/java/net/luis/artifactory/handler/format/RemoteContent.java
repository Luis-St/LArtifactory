package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.ArtifactService;
import net.luis.artifactory.repository.ProxyService;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.Consumer;

/**
 * Fetches the content of remote repositories from their upstream.<br>
 * <p>
 *     Metadata documents (packuments, project pages, index files, registrations) change upstream, they are kept in the database
 *     and fetched again once they are older than {@code ARTIFACTORY_REMOTE_METADATA_TTL_MINUTES}, revalidated with the entity tag of the stored copy.
 *     If the upstream does not answer, the stale copy is used, because an outdated version list is more useful than a failed build.
 *     They are cached whether the repository caches artifacts or not, because every download of a package format is resolved from them.
 * </p>
 * <p>
 *     Artifacts (tarballs, wheels, packages, crates) never change once published, a cached artifact is served without asking the upstream again.
 *     Without {@code cacheEnabled} they are streamed from the upstream on every request.
 * </p>
 */
final class RemoteContent {

	private static final Logger LOGGER = LoggerFactory.getLogger(RemoteContent.class);
	private static final int MAX_URL_LENGTH = 2048;
	/**
	 * The creator of cached files and versions, they were not published by a user.<br>
	 */
	static final String CREATOR = ArtifactService.REMOTE_CACHE_CREATOR;
	private final Services services;

	RemoteContent(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}

	/**
	 * Returns a metadata document of a remote repository, the stored copy while it is younger than the time to live, otherwise the upstream document.<br>
	 *
	 * @param key The key of the document within the repository
	 * @param uri The upstream url of the document
	 * @param headers Additional request headers, e.g. {@code Accept}
	 * @param maxSize The maximum size of the document in bytes, a larger document is not used
	 * @return The document, the stale copy if the upstream does not answer, null if neither exists
	 */
	@Nullable
	Document document(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String key, @NonNull URI uri, @NonNull Map<String, String> headers, int maxSize) throws SqlException {
		return this.document(repository, remote, key, uri, headers, maxSize, null);
	}
	
	/**
	 * Returns a metadata document of a remote repository like {@link #document(RepositoryEntity, RemoteConfigEntity, String, URI, Map, int)},
	 * a fetched document that the validator rejects is not stored, so it never replaces a valid stored copy.<br>
	 *
	 * @param validator Checks a fetched document and throws an {@link IllegalArgumentException} with the reason if it is not valid, null accepts every document
	 * @throws HttpError 502 if the fetched document is not valid and no stored copy exists
	 */
	@Nullable
	Document document(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String key, @NonNull URI uri, @NonNull Map<String, String> headers, int maxSize,
					  @Nullable Consumer<String> validator) throws SqlException {
		return this.lookup(repository, remote, key, uri, headers, maxSize, validator).document();
	}
	
	/**
	 * Returns a metadata document of a remote repository like {@link #document(RepositoryEntity, RemoteConfigEntity, String, URI, Map, int, Consumer)},
	 * and tells a document the upstream does not have apart from an upstream that does not answer.<br>
	 * Protocols such as the Go module proxy protocol treat {@code 404} and {@code 410} as "not found, ask the next source",
	 * so an unreachable upstream must not be answered like a missing document.<br>
	 *
	 * @return The document and, if there is none, whether the upstream answered that it does not exist
	 * @throws HttpError 502 if the fetched document is not valid and no stored copy exists
	 */
	@NonNull
	Lookup lookup(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String key, @NonNull URI uri, @NonNull Map<String, String> headers, int maxSize,
				  @Nullable Consumer<String> validator) throws SqlException {
		RemoteMetadataEntity stored = this.services.repositories().remoteMetadata(repository.name(), key);
		Duration ttl = Duration.ofMinutes(this.services.config().remoteMetadataTtlMinutes());
		if (stored != null && stored.fetchedAt().plus(ttl).isAfter(Instant.now())) {
			return Lookup.of(stored);
		}
		Map<String, String> request = new HashMap<>(headers);
		request.put("Accept-Encoding", "gzip");
		if (stored != null && stored.etag() != null) {
			request.put("If-None-Match", stored.etag());
		} else if (stored != null && stored.lastModified() != null) {
			request.put("If-Modified-Since", stored.lastModified());
		}
		ProxyService.Response response = this.services.proxy().send(remote, "GET", uri, request, null);
		if (response != null && response.status() != 200 && response.status() != 304) {
			response.closeQuietly();
			int status = response.status();
			// A stored copy is still used, an outdated document is more useful than a failed build
			return stored != null ? Lookup.of(stored) : new Lookup(null, status == 404 || status == 410 ? status : 0);
		}
		if (response == null) {
			return stored == null ? Lookup.UNAVAILABLE : Lookup.of(stored);
		}
		byte[] data;
		try (response) {
			if (response.status() == 304) {
				if (stored == null) {
					return Lookup.UNAVAILABLE;
				}
				this.services.repositories().touchRemoteMetadata(repository.name(), key);
				return Lookup.of(stored);
			}
			data = response.body().readNBytes(maxSize + 1);
		} catch (IOException e) {
			LOGGER.warn("Failed to read {} from the upstream of {}: {}", uri, repository.name(), e.getMessage());
			return stored == null ? Lookup.UNAVAILABLE : Lookup.of(stored);
		}
		if (data.length > maxSize) {
			LOGGER.warn("Upstream metadata {} of {} exceeds {} bytes", uri, repository.name(), maxSize);
			return stored == null ? Lookup.UNAVAILABLE : Lookup.of(stored);
		}
		String content = new String(data, StandardCharsets.UTF_8);
		if (validator != null) {
			try {
				validator.accept(content);
			} catch (IllegalArgumentException e) {
				LOGGER.warn("Upstream metadata {} of {} is not valid: {}", uri, repository.name(), e.getMessage());
				if (stored == null) {
					throw HttpError.of(502, "Upstream metadata " + key + " of " + repository.name() + " is not valid: " + e.getMessage());
				}
				return Lookup.of(stored);
			}
		}
		String url = response.uri().toString().length() <= MAX_URL_LENGTH ? response.uri().toString() : uri.toString();
		RemoteMetadataEntity fetched = new RemoteMetadataEntity(repository.name(), key, content, response.contentType(), url,
			response.etag(), response.lastModified(), Instant.now());
		this.services.repositories().storeRemoteMetadata(fetched);
		return Lookup.of(fetched);
	}

	/**
	 * Serves an artifact of a remote repository: the cached copy if there is one, otherwise the upstream artifact,
	 * which is cached first if the repository caches artifacts and streamed otherwise.<br>
	 *
	 * @param path The path the artifact is cached at
	 * @param uri The upstream url of the artifact
	 * @param version The package version the artifact belongs to, recorded with the cached file so it shows up like a published version
	 * @param digests The digests the metadata declares for the artifact by algorithm ({@code sha256}, {@code sha1}, {@code sha512}), checked before caching
	 * @return true if the request was served, false if the artifact is neither cached nor available upstream
	 */
	boolean serveArtifact(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String path, @NonNull URI uri,
						  @Nullable CachedVersion version, @NonNull Map<String, String> digests) throws Exception {
		FileEntity cached = this.services.artifacts().get(repository.name(), path);
		if (cached != null) {
			this.services.artifacts().serve(ctx, cached, "application/octet-stream");
			return true;
		}
		if (!remote.cacheEnabled()) {
			return this.stream(ctx, remote, path, uri, "application/octet-stream");
		}
		if (Requests.isHead(ctx) || ctx.header("Range") != null) {
			RemoteFile file = this.fetch(repository, remote, path, uri, null, version, digests, "application/octet-stream");
			if (file == null) {
				return false;
			}
			this.serve(ctx, file, "application/octet-stream");
			return true;
		}
		return this.teeArtifact(ctx, repository, remote, path, uri, version, digests);
	}
	
	/**
	 * Sends an upstream artifact to the client while it is stored, and records the stored file once it matched the digests of the metadata.<br>
	 * A large artifact would otherwise be sent only once it was downloaded completely, a client such as pip gives up when no byte arrives for 15 seconds.
	 * The client receives the bytes before they are checked, it checks the digests of the same metadata itself, and a file that does not match is not cached.
	 * A client that disconnects does not stop the download, so the artifact is cached all the same.<br>
	 *
	 * @return false if the upstream does not have the artifact
	 */
	private boolean teeArtifact(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String path, @NonNull URI uri,
								@Nullable CachedVersion version, @NonNull Map<String, String> digests) throws Exception {
		ProxyService.Response response = this.services.proxy().open(remote, uri, Map.of());
		if (response == null) {
			return false;
		}
		ctx.status(200).contentType("application/octet-stream");
		ctx.header("X-Content-Type-Options", "nosniff");
		ctx.header("Content-Disposition", "attachment; filename=\"" + PathRepositoryHandler.fileName(path).replaceAll("[^A-Za-z0-9._-]", "_") + "\"");
		if (response.contentLength() >= 0) {
			ctx.header("Content-Length", String.valueOf(response.contentLength()));
		}
		StoredBlob blob;
		TeeInputStream tee = new TeeInputStream(response.body(), ctx.res().getOutputStream());
		try (response) {
			blob = this.services.artifacts().upload(tee);
		} catch (IOException | HttpError e) {
			LOGGER.warn("Failed to cache {} from the upstream of {}: {}", path, repository.name(), e.getMessage());
			throw abort(ctx, "The upstream artifact " + path + " could not be fetched");
		}
		for (Map.Entry<String, String> digest : digests.entrySet()) {
			if (!blob.digest(digest.getKey()).equalsIgnoreCase(digest.getValue())) {
				this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
				LOGGER.warn("Upstream artifact {} of {} does not match the {} digest of its metadata, it was not cached", uri, repository.name(), digest.getKey());
				// The last chunk is held back, the client receives an incomplete response instead of an artifact that does not match
				throw abort(ctx, "Upstream artifact " + path + " does not match the checksum of its metadata");
			}
		}
		tee.finish();
		RemoteFile file = this.store(repository, path, blob, "application/octet-stream", version);
		if (file.cached()) {
			this.services.downloads().record(file.file());
		}
		return true;
	}
	
	/**
	 * Fails a response whose body was partly sent: an error if nothing reached the client yet, otherwise the connection is aborted,
	 * because the body has to stay incomplete.<br>
	 */
	@NonNull
	private static HttpError abort(@NonNull Context ctx, @NonNull String message) {
		if (!ctx.res().isCommitted()) {
			ctx.res().reset();
			return HttpError.of(502, message);
		}
		throw new UncheckedIOException(new IOException(message));
	}
	
	/**
	 * Copies everything that is read to an output, the last chunk only once {@link #finish()} confirmed the content,
	 * the reading goes on if the output fails, e.g. because the client disconnected.<br>
	 */
	private static final class TeeInputStream extends FilterInputStream {
		
		private final OutputStream output;
		private byte @Nullable [] pending;
		private boolean failed;
		
		private TeeInputStream(@NonNull InputStream input, @NonNull OutputStream output) {
			super(input);
			this.output = output;
		}
		
		private void write(byte @Nullable [] chunk) {
			if (this.failed || chunk == null) {
				return;
			}
			try {
				this.output.write(chunk);
			} catch (IOException e) {
				this.failed = true;
			}
		}
		
		private void copy(byte @NonNull [] buffer, int offset, int length) {
			if (length > 0) {
				this.write(this.pending);
				this.pending = Arrays.copyOfRange(buffer, offset, offset + length);
			}
		}
		
		@Override
		public int read() throws IOException {
			int value = super.read();
			if (value >= 0) {
				this.copy(new byte[] { (byte) value }, 0, 1);
			}
			return value;
		}
		
		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			int read = super.read(buffer, offset, length);
			this.copy(buffer, offset, read);
			return read;
		}
		
		/**
		 * Writes the held back chunk once the content was checked.<br>
		 */
		private void finish() {
			this.write(this.pending);
			this.pending = null;
			if (!this.failed) {
				try {
					this.output.flush();
				} catch (IOException e) {
					this.failed = true;
				}
			}
		}
	}
	
	/**
	 * Serves an artifact of a remote repository like {@link #serveArtifact}, but tells an artifact the upstream does not have apart from an upstream that does not answer.<br>
	 * No digest is checked, the format has to declare none or the client verifies the artifact itself.<br>
	 *
	 * @param count Whether a download of the cached file counts towards its download statistics
	 * @return 200 if the request was served, 404 or 410 if the upstream answered so, 502 if the upstream did not answer or the artifact could not be fetched
	 */
	int serveArtifactWithStatus(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String path, @NonNull URI uri,
								@Nullable CachedVersion version, @NonNull String contentType, boolean count) throws Exception {
		FileEntity cached = this.services.artifacts().get(repository.name(), path);
		if (cached != null) {
			this.serve(ctx, new RemoteFile(cached, count), contentType);
			return 200;
		}
		ProxyService.Response response = this.services.proxy().send(remote, "GET", uri, Map.of(), null);
		if (response == null) {
			return 502;
		}
		if (response.status() != 200) {
			response.closeQuietly();
			return response.status() == 404 || response.status() == 410 ? response.status() : 502;
		}
		if (!remote.cacheEnabled()) {
			this.pass(ctx, response, path, contentType);
			return 200;
		}
		StoredBlob blob;
		try (response) {
			blob = this.services.artifacts().upload(response.body());
		} catch (IOException | HttpError e) {
			LOGGER.warn("Failed to cache {} from the upstream of {}: {}", path, repository.name(), e.getMessage());
			return 502;
		}
		RemoteFile file = this.store(repository, path, blob, contentType, version);
		this.serve(ctx, count ? file : new RemoteFile(file.file(), false), contentType);
		return 200;
	}
	
	/**
	 * Writes a file of a remote repository to the response, a file that was not cached has no download statistics.<br>
	 */
	void serve(@NonNull Context ctx, @NonNull RemoteFile file, @NonNull String contentType) throws IOException {
		if (file.cached()) {
			this.services.artifacts().serve(ctx, file.file(), contentType);
		} else {
			this.services.artifacts().serveUncounted(ctx, file.file());
		}
	}

	/**
	 * Returns the cached copy of a file of a remote repository with caching enabled, fetching it from the upstream if it is not cached yet.<br>
	 * A volatile file is fetched again once its copy is older than the configured time to live, the stale copy is kept and served if the upstream does not answer.<br>
	 *
	 * @param refresh Whether the file can change upstream (e.g. Maven metadata), it is then fetched again once the cached copy expired
	 * @return The cached or fetched file, null if it is neither cached nor available upstream
	 */
	@Nullable
	RemoteFile cached(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String path, @NonNull URI uri, boolean refresh, @NonNull String contentType) throws Exception {
		FileEntity cached = this.services.artifacts().get(repository.name(), path);
		Duration ttl = Duration.ofMinutes(this.services.config().remoteMetadataTtlMinutes());
		if (cached != null && (!refresh || cached.createdAt().plus(ttl).isAfter(Instant.now()))) {
			return new RemoteFile(cached, true);
		}
		return this.fetch(repository, remote, path, uri, cached, null, Map.of(), contentType);
	}

	/**
	 * Fetches a file from the upstream and caches it.<br>
	 * A fetched file that would exceed the storage quota of the repository is not cached but still returned,
	 * because a build should not fail only because the cache is full. Its blob is removed by the maintenance job.<br>
	 *
	 * @param stale The cached copy that expired, returned if the upstream does not answer
	 * @param fallbackType The content type if the upstream sends none
	 * @throws HttpError 502 if the fetched file does not match a declared digest
	 */
	@Nullable
	private RemoteFile fetch(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String path, @NonNull URI uri, @Nullable FileEntity stale,
							 @Nullable CachedVersion version, @NonNull Map<String, String> digests, @NonNull String fallbackType) throws Exception {
		ProxyService.Response response = this.services.proxy().open(remote, uri, Map.of());
		if (response == null) {
			return stale == null ? null : new RemoteFile(stale, true);
		}
		StoredBlob blob;
		try (response) {
			blob = this.services.artifacts().upload(response.body());
		} catch (IOException | HttpError e) {
			LOGGER.warn("Failed to cache {} from the upstream of {}: {}", path, repository.name(), e.getMessage());
			return stale == null ? null : new RemoteFile(stale, true);
		}
		for (Map.Entry<String, String> digest : digests.entrySet()) {
			if (!blob.digest(digest.getKey()).equalsIgnoreCase(digest.getValue())) {
				this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
				LOGGER.warn("Upstream artifact {} of {} does not match the {} digest of its metadata", uri, repository.name(), digest.getKey());
				throw HttpError.of(502, "Upstream artifact " + path + " does not match the checksum of its metadata");
			}
		}
		String contentType = response.contentType() != null && !response.contentType().isBlank() ? response.contentType() : fallbackType;
		return this.store(repository, path, blob, contentType, version);
	}
	
	/**
	 * Records a fetched blob as cached file of a remote repository, with its package version if it belongs to one.<br>
	 * A file that would exceed the storage quota of the repository is not cached but still returned,
	 * because a build should not fail only because the cache is full. Its blob is removed by the maintenance job.<br>
	 * A file a concurrent request cached first is returned instead.<br>
	 */
	@NonNull
	RemoteFile store(@NonNull RepositoryEntity repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable CachedVersion version) throws SqlException {
		String packageName = version == null ? null : version.packageName();
		String versionName = version == null ? null : version.version();
		try {
			FileEntity file = this.services.artifacts().transaction(work -> {
				FileEntity stored = this.services.artifacts().putCached(work, repository.name(), path, blob, contentType, packageName, versionName, version == null ? null : version.fileMetadata());
				if (version != null) {
					this.services.packages().ensure(work, repository.name(), version.packageName(), version.version(), version.metadata(), CREATOR);
				}
				return stored;
			});
			return new RemoteFile(file, true);
		} catch (HttpError e) {
			if (e.status() != 507) {
				throw e;
			}
			LOGGER.info("Not caching {} in {}, the storage quota of the repository is exhausted", path, repository.name());
			return new RemoteFile(uncached(repository, path, blob, contentType, packageName, versionName), false);
		} catch (SqlException e) {
			if (!SqlErrors.isUniqueViolation(e)) {
				throw e;
			}
			// A concurrent request for the same path cached it first, its copy is served
			FileEntity concurrent = this.services.artifacts().get(repository.name(), path);
			if (concurrent == null) {
				throw e;
			}
			return new RemoteFile(concurrent, true);
		}
	}
	
	/**
	 * Describes a fetched blob that is served without recording it as a file of the repository, it has no download statistics.<br>
	 */
	@NonNull
	static FileEntity uncached(@NonNull RepositoryEntity repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version) {
		return new FileEntity(repository.name(), path, packageName, version, blob.size(), blob.sha256(), blob.sha1(), blob.md5(), blob.sha512(), contentType, null, Instant.now(), null);
	}
	
	/**
	 * Streams an upstream file to the client without storing it, the upstream response is closed once the response was written.<br>
	 */
	boolean stream(@NonNull Context ctx, @NonNull RemoteConfigEntity remote, @NonNull String path, @NonNull URI uri, @NonNull String fallbackType) {
		ProxyService.Response response = this.services.proxy().open(remote, uri, Map.of());
		if (response == null) {
			return false;
		}
		this.pass(ctx, response, path, fallbackType);
		return true;
	}
	
	/**
	 * Writes an open upstream response to the client without storing it, the upstream response is closed once the response was written.<br>
	 *
	 * @param path The path the file is served at, its name becomes the name of the download, null for a response that is no file
	 */
	void pass(@NonNull Context ctx, ProxyService.@NonNull Response response, @Nullable String path, @NonNull String fallbackType) {
		String contentType = response.contentType() != null && !response.contentType().isBlank() ? response.contentType() : fallbackType;
		ctx.status(200).contentType(contentType);
		ctx.header("X-Content-Type-Options", "nosniff");
		if (path != null) {
			ctx.header("Content-Disposition", "attachment; filename=\"" + PathRepositoryHandler.fileName(path).replaceAll("[^A-Za-z0-9._-]", "_") + "\"");
		}
		if (response.contentLength() >= 0) {
			ctx.header("Content-Length", String.valueOf(response.contentLength()));
		}
		if (Requests.isHead(ctx)) {
			response.closeQuietly();
			return;
		}
		ctx.result(response.body());
	}

	/**
	 * Reads a small file of a remote repository, cached if the repository caches.<br>
	 *
	 * @return The content, null if the file does not exist or is larger than the limit
	 */
	byte @Nullable [] read(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String path, @NonNull URI uri, boolean refresh, int limit) throws Exception {
		InputStream input;
		if (remote.cacheEnabled()) {
			RemoteFile file = this.cached(repository, remote, path, uri, refresh, PathRepositoryHandler.contentType(path));
			if (file == null || file.file().size() > limit) {
				return null;
			}
			input = this.services.artifacts().blobStore().open(file.file().sha256());
		} else {
			ProxyService.Response response = this.services.proxy().open(remote, uri, Map.of());
			if (response == null) {
				return null;
			}
			input = response.body();
		}
		try (input) {
			byte[] data = input.readNBytes(limit + 1);
			return data.length > limit ? null : data;
		} catch (IOException e) {
			LOGGER.warn("Failed to read {} from the upstream of {}: {}", path, repository.name(), e.getMessage());
			return null;
		}
	}

	/**
	 * A metadata document of an upstream.<br>
	 *
	 * @param content The document
	 * @param contentType The content type of the upstream response
	 * @param uri The url that answered, relative links of the document resolve against it
	 */
	record Document(@NonNull String content, @Nullable String contentType, @NonNull URI uri) {

		@NonNull
		private static Document of(@NonNull RemoteMetadataEntity entity) {
			URI uri;
			try {
				uri = URI.create(entity.url());
			} catch (IllegalArgumentException e) {
				uri = URI.create("about:blank");
			}
			return new Document(entity.content(), entity.contentType(), uri);
		}
	}

	/**
	 * The result of a lookup of a metadata document.<br>
	 *
	 * @param document The document, null if the upstream has none or did not answer
	 * @param missing 404 or 410 if the upstream answered that the document does not exist, 0 otherwise
	 */
	record Lookup(@Nullable Document document, int missing) {
		
		/**
		 * The upstream did not answer and no stored copy exists.<br>
		 */
		static final Lookup UNAVAILABLE = new Lookup(null, 0);
		
		@NonNull
		private static Lookup of(@NonNull RemoteMetadataEntity entity) {
			return new Lookup(Document.of(entity), 0);
		}
	}
	
	/**
	 * The package version a cached artifact belongs to, it is recorded like a published version so cached packages show up in the package lists.<br>
	 *
	 * @param metadata The metadata of the version in the format of a published version of the type
	 * @param fileMetadata The metadata of the file in the format of a published file of the type, null if the type has none
	 */
	record CachedVersion(@NonNull String packageName, @NonNull String version, @NonNull String metadata, @Nullable String fileMetadata) {}

	/**
	 * A file of a remote repository, cached or fetched without caching it.<br>
	 *
	 * @param cached Whether the file is stored in the repository, a file that is not stored has no download statistics
	 */
	record RemoteFile(@NonNull FileEntity file, boolean cached) {}
}
