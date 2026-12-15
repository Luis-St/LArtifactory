package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.handler.format.DebianPackage.Control;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.SigningKey;
import net.luis.artifactory.repository.OpenPgpVerifier;
import net.luis.artifactory.repository.ProxyService;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.utils.io.database.exception.SqlException;
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Proxies an upstream apt repository for a remote Debian repository.<br>
 * <p>
 *     Without an upstream key the indexes below {@code dists/} are passed through unchanged, clients verify them with the key of the upstream.
 *     With an upstream key the {@code Release} of the upstream is verified against it and signed again with the key of this server,
 *     so clients trust one key for every repository of the server. The {@code Release} text stays as the upstream signed it,
 *     the hashes of its indexes therefore still match the upstream files and no index has to be generated.
 * </p>
 * <p>
 *     Every index is checked against the size and the hash of the {@code Release} before it is served and cached by its hash,
 *     and a package of the pool is checked against the hash of the {@code Packages} index that lists it before it is cached.
 * </p>
 */
final class DebianRemote {

	private static final Logger LOGGER = LoggerFactory.getLogger(DebianRemote.class);
	private static final int MAX_RELEASE_SIZE = 16 * 1024 * 1024;
	/**
	 * The number of files of the parsed {@code Packages} indexes whose hashes are kept to verify pool downloads, about 75 MB.<br>
	 * A distribution of Ubuntu has one index per component and architecture, and an install from {@code noble}, {@code noble-updates} and {@code noble-security}
	 * reads about a dozen of them, the indexes of {@code universe} list about 60000 files each.<br>
	 */
	private static final int MAX_POOL_ENTRIES = 300_000;
	private static final int MAX_SIGNED_RELEASES = 1024;
	private final Services services;
	private final RemoteContent remoteContent;
	private final Supplier<SigningKey> signingKey;
	private final Map<String, Signed> signed = new ConcurrentHashMap<>();
	private final Map<String, Seen> seen = new ConcurrentHashMap<>();
	private final Map<String, PGPPublicKeyRingCollection> keys = new ConcurrentHashMap<>();
	/**
	 * The parsed indexes by repository and sha256 of the uncompressed index, the least recently used first.<br>
	 */
	private final LinkedHashMap<String, Map<String, PoolHash>> poolIndexes = new LinkedHashMap<>(16, 0.75f, true);
	private long poolEntries;

	DebianRemote(@NonNull Services services, @NonNull RemoteContent remoteContent, @NonNull Supplier<SigningKey> signingKey) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
		this.remoteContent = Objects.requireNonNull(remoteContent, "Remote content must not be null");
		this.signingKey = Objects.requireNonNull(signingKey, "Signing key must not be null");
	}

	@NonNull
	private static String contentType(@NonNull String name) {
		if (name.endsWith(".gz")) {
			return "application/gzip";
		}
		return name.endsWith(".xz") ? "application/x-xz" : "text/plain; charset=utf-8";
	}

	/**
	 * Returns the architecture of a package file named {@code {package}_{version}_{architecture}.deb}, null for another name.<br>
	 */
	@Nullable
	static String architecture(@NonNull String fileName) {
		int dot = fileName.lastIndexOf('.');
		int underscore = fileName.lastIndexOf('_');
		return dot < 0 || underscore < 0 || underscore > dot ? null : fileName.substring(underscore + 1, dot);
	}

	/**
	 * Returns the package name of a pool file named {@code {package}_{version}_{architecture}.deb}, the access to a file is checked by it before anything is fetched.<br>
	 */
	@NonNull
	static String packageName(@NonNull String path) {
		String fileName = path.substring(path.lastIndexOf('/') + 1);
		int underscore = fileName.indexOf('_');
		return underscore < 0 ? fileName : fileName.substring(0, underscore);
	}

	@Nullable
	private PGPPublicKeyRingCollection keys(@NonNull RemoteConfigEntity remote) {
		if (remote.upstreamKey() == null) {
			return null;
		}
		if (this.keys.size() > MAX_SIGNED_RELEASES) {
			this.keys.clear();
		}
		return this.keys.computeIfAbsent(remote.upstreamKey(), OpenPgpVerifier::publicKeys);
	}

	@NonNull
	private static URI uri(@NonNull RemoteConfigEntity remote, @NonNull String path) {
		URI uri = ProxyService.resolve(remote, path);
		if (uri == null) {
			throw HttpError.of(502, "Invalid upstream url of repository " + remote.repository());
		}
		return uri;
	}

	/**
	 * Returns the {@code Release} of a distribution of the upstream: the signed text of {@code InRelease}, or {@code Release} if the upstream has no {@code InRelease}.<br>
	 * With an upstream key the signature has to verify against it, a fetched document that does not verify never replaces the stored one.
	 * The stored document is verified again on every use, so a key that changed applies to the stored documents as well.<br>
	 *
	 * @return The release, null if the upstream does not have the distribution
	 * @throws HttpError 502 if the release does not verify against the upstream key
	 */
	@Nullable
	UpstreamRelease release(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String distribution) throws SqlException {
		PGPPublicKeyRingCollection keys = this.keys(remote);
		String prefix = "dists/" + distribution + "/";
		Consumer<String> inReleaseCheck = keys == null ? OpenPgpVerifier::clearSignedText : content -> OpenPgpVerifier.verifyClearSigned(content, keys);
		RemoteContent.Document inRelease = this.remoteContent.document(repository, remote, prefix + "InRelease", uri(remote, prefix + "InRelease"), Map.of(), MAX_RELEASE_SIZE, inReleaseCheck);
		String text;
		try {
			if (inRelease != null) {
				text = keys == null ? OpenPgpVerifier.clearSignedText(inRelease.content()) : OpenPgpVerifier.verifyClearSigned(inRelease.content(), keys);
			} else {
				RemoteContent.Document signature = keys == null ? null : this.remoteContent.document(repository, remote, prefix + "Release.gpg", uri(remote, prefix + "Release.gpg"), Map.of(), MAX_RELEASE_SIZE);
				if (keys != null && signature == null) {
					return null;
				}
				Consumer<String> releaseCheck = keys == null ? null : content -> OpenPgpVerifier.verifyDetached(content.getBytes(StandardCharsets.UTF_8), signature.content(), keys);
				RemoteContent.Document release = this.remoteContent.document(repository, remote, prefix + "Release", uri(remote, prefix + "Release"), Map.of(), MAX_RELEASE_SIZE, releaseCheck);
				if (release == null) {
					return null;
				}
				if (releaseCheck != null) {
					releaseCheck.accept(release.content());
				}
				text = release.content();
			}
		} catch (IllegalArgumentException e) {
			throw HttpError.of(502, "The Release of " + distribution + " of the upstream of " + repository.name() + " does not verify against the upstream key: " + e.getMessage());
		}
		UpstreamRelease release = new UpstreamRelease(text, DebianIndex.parseRelease(text), inRelease == null ? null : inRelease.content(), keys != null);
		this.pruneIndexes(repository, remote, distribution, release);
		return release;
	}

	/**
	 * Serves a file below {@code dists/{distribution}/} of a remote repository.<br>
	 */
	void serveIndex(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String distribution, @NonNull List<String> rest) throws Exception {
		RemoteConfigEntity remote = Objects.requireNonNull(this.services.repositories().remoteConfig(repository.name()), "Remote configuration of " + repository.name());
		UpstreamRelease release = this.release(repository, remote, distribution);
		if (release == null) {
			throw HttpError.notFound("No such distribution: " + distribution);
		}
		String path = String.join("/", rest);
		String prefix = "dists/" + distribution + "/";
		ctx.header("Cache-Control", "no-cache");
		if (release.verified() && List.of("InRelease", "Release", "Release.gpg").contains(path)) {
			Signed signed = this.signed(repository, distribution, release.text());
			byte[] content = switch (path) {
				case "InRelease" -> signed.inRelease();
				case "Release" -> release.text().getBytes(StandardCharsets.UTF_8);
				default -> signed.releaseGpg();
			};
			DebianHandler.serveBytes(ctx, content, "Release.gpg".equals(path) ? "application/pgp-signature" : "text/plain; charset=utf-8", signed.date());
			return;
		}
		if ("InRelease".equals(path) || "Release".equals(path) || "Release.gpg".equals(path)) {
			// Passed through unchanged, the client verifies them with the key of the upstream
			String content = "InRelease".equals(path) ? release.inRelease() : null;
			if (!"InRelease".equals(path)) {
				RemoteContent.Document document = this.remoteContent.document(repository, remote, prefix + path, uri(remote, prefix + path), Map.of(), MAX_RELEASE_SIZE);
				content = document == null ? null : document.content();
			}
			if (content == null) {
				throw HttpError.notFound();
			}
			DebianHandler.serveBytes(ctx, content.getBytes(StandardCharsets.UTF_8), "Release.gpg".equals(path) ? "application/pgp-signature" : "text/plain; charset=utf-8", null);
			return;
		}
		DebianIndex.Entry entry;
		int byHash = rest.indexOf("by-hash");
		if (byHash >= 0 && rest.size() == byHash + 3) {
			String directory = String.join("/", rest.subList(0, byHash));
			String hex = rest.get(byHash + 2).toLowerCase(Locale.ROOT);
			entry = release.index().byHash(directory, rest.get(byHash + 1), hex);
			if (entry == null && "SHA256".equals(rest.get(byHash + 1))) {
				// An index of the previous release, a client that fetched the previous InRelease still finds it while it is cached
				FileEntity previous = this.services.artifacts().get(repository.name(), prefix + path);
				if (previous != null) {
					this.services.artifacts().serveUncounted(ctx, previous);
					return;
				}
			}
		} else {
			entry = release.index().entries().get(path);
		}
		RemoteContent.RemoteFile file = entry == null || entry.sha256() == null ? null : this.indexFile(repository, remote, distribution, release.index(), entry);
		if (file == null) {
			throw HttpError.notFound();
		}
		this.services.artifacts().serveUncounted(ctx, file.file());
	}

	/**
	 * Returns the {@code Release} signed with the key of this server, generated once per text and kept while the upstream text does not change.<br>
	 */
	@NonNull
	private Signed signed(@NonNull RepositoryEntity repository, @NonNull String distribution, @NonNull String text) {
		String key = repository.name() + "\0" + distribution;
		// The key is part of the hash, so a key restored from a backup signs the text again
		String hash = BlobStore.sha256Hex(this.signingKey.get().signingFingerprint() + "\0" + text);
		Signed current = this.signed.get(key);
		if (current != null && current.hash().equals(hash)) {
			return current;
		}
		synchronized (this.signed) {
			current = this.signed.get(key);
			if (current != null && current.hash().equals(hash)) {
				return current;
			}
			Instant date = DebianHandler.generationDate(current == null ? null : current.date());
			SigningKey signer = this.signingKey.get();
			Signed generated = new Signed(hash, date, signer.clearSign(text, date).getBytes(StandardCharsets.UTF_8),
				signer.detachedSignature(text.getBytes(StandardCharsets.UTF_8), date).getBytes(StandardCharsets.US_ASCII));
			if (this.signed.size() >= MAX_SIGNED_RELEASES) {
				this.signed.clear();
			}
			this.signed.put(key, generated);
			return generated;
		}
	}

	/**
	 * Returns an index of the upstream, checked against the size and the hash of the {@code Release}. The index is cached below
	 * {@code dists/{distribution}/{directory}/by-hash/SHA256/{hex}}, where it never changes, and fetched by hash if the upstream supports it.<br>
	 * Without caching the fetched index is still stored to check it before it is served, but not recorded, the maintenance job removes it.<br>
	 *
	 * @return The index, null if the upstream does not have it
	 * @throws HttpError 502 if the upstream index does not match the hash of the {@code Release}
	 */
	RemoteContent.@Nullable RemoteFile indexFile(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String distribution, DebianIndex.@NonNull Release release,
									   DebianIndex.@NonNull Entry entry) throws Exception {
		String sha256 = Objects.requireNonNull(entry.sha256());
		String prefix = "dists/" + distribution + "/" + (entry.directory().isEmpty() ? "" : entry.directory() + "/");
		String path = prefix + "by-hash/SHA256/" + sha256;
		FileEntity cached = this.services.artifacts().get(repository.name(), path);
		if (cached != null) {
			return new RemoteContent.RemoteFile(cached, true);
		}
		List<URI> candidates = new ArrayList<>();
		if (release.acquireByHash()) {
			candidates.add(uri(remote, path));
		}
		candidates.add(uri(remote, "dists/" + distribution + "/" + entry.path()));
		boolean mismatch = false;
		for (URI uri : candidates) {
			ProxyService.Response response = this.services.proxy().open(remote, uri, Map.of());
			if (response == null) {
				continue;
			}
			StoredBlob blob;
			try (response) {
				blob = this.services.artifacts().upload(response.body());
			} catch (IOException | HttpError e) {
				LOGGER.warn("Failed to fetch {} from the upstream of {}: {}", uri, repository.name(), e.getMessage());
				continue;
			}
			if (blob.size() != entry.size() || !blob.sha256().equals(sha256)) {
				this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
				LOGGER.warn("Upstream index {} of {} does not match the hash of its Release", uri, repository.name());
				mismatch = true;
				continue;
			}
			String contentType = contentType(entry.path());
			if (!remote.cacheEnabled()) {
				return new RemoteContent.RemoteFile(RemoteContent.uncached(repository, path, blob, contentType, null, null), false);
			}
			return this.remoteContent.store(repository, path, blob, contentType, null);
		}
		if (mismatch) {
			throw HttpError.of(502, "Upstream index " + entry.path() + " of " + distribution + " does not match the hash of its Release");
		}
		return null;
	}

	/**
	 * Calls the consumer for every paragraph of the {@code Packages} index of a component and an architecture of the upstream.<br>
	 *
	 * @return false if the release lists no such index or the upstream does not have it
	 */
	boolean packages(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String distribution, @NonNull UpstreamRelease release, @NonNull String component,
					 @NonNull String architecture, @NonNull Consumer<String> consumer) throws Exception {
		DebianIndex.Entry entry = release.index().packages(component, architecture);
		RemoteContent.RemoteFile file = entry == null ? null : this.indexFile(repository, remote, distribution, release.index(), entry);
		if (file == null) {
			return false;
		}
		try (InputStream input = DebianIndex.decompress(entry.path(), this.services.artifacts().blobStore().open(file.file().sha256()))) {
			DebianIndex.paragraphs(input, consumer);
		}
		return true;
	}

	/**
	 * Drops the cached indexes that neither the new nor the previous {@code Release} of a distribution lists, once the upstream published a new one.
	 * The indexes of the previous release are kept, so a client that fetched the previous {@code InRelease} still finds them by hash.<br>
	 */
	private void pruneIndexes(@NonNull RepositoryEntity repository, @NonNull RemoteConfigEntity remote, @NonNull String distribution, @NonNull UpstreamRelease release) throws SqlException {
		String key = repository.name() + "\0" + distribution;
		String hash = BlobStore.sha256Hex(release.text());
		Set<String> hashes = new HashSet<>();
		release.index().entries().values().forEach(entry -> hashes.add(entry.sha256()));
		Seen previous = this.seen.get(key);
		if (previous != null && previous.hash().equals(hash)) {
			return;
		}
		if (this.seen.size() >= MAX_SIGNED_RELEASES) {
			this.seen.clear();
		}
		this.seen.put(key, new Seen(hash, hashes));
		if (previous == null || !remote.cacheEnabled()) {
			return;
		}
		for (FileEntity file : this.services.artifacts().list(repository.name(), "dists/" + distribution + "/")) {
			String hex = file.path().substring(file.path().lastIndexOf('/') + 1);
			if (!hashes.contains(hex) && !previous.hashes().contains(hex)) {
				this.services.artifacts().deleteCached(repository.name(), file.path());
			}
		}
	}

	/**
	 * Serves a file of the pool of a remote repository. A package that a cached {@code Packages} index lists is checked against its hash and cached with its version,
	 * read from the control file of the package as for an upload. Without caching, or if no cached index lists the file, it is streamed, apt checks the hash itself.<br>
	 *
	 * @return true if the request was served, false if neither the cache nor the upstream has the file or the caller may not read it
	 * @throws HttpError 502 if the upstream file does not match the hash of its index
	 */
	boolean servePool(@NonNull Context ctx, @NonNull RepositoryAccess access, @NonNull String path) throws Exception {
		RepositoryEntity repository = access.repository();
		if (!access.allows(AccessLevel.READ, packageName(path))) {
			return false;
		}
		FileEntity cached = this.services.artifacts().get(repository.name(), path);
		if (cached != null) {
			this.services.artifacts().serve(ctx, cached, DebianHandler.CONTENT_TYPE);
			return true;
		}
		RemoteConfigEntity remote = this.services.repositories().remoteConfig(repository.name());
		if (remote == null) {
			return false;
		}
		URI uri = uri(remote, path);
		PoolHash expected = remote.cacheEnabled() ? this.poolHash(repository, path) : null;
		if (expected == null) {
			return this.remoteContent.stream(ctx, remote, path, uri, DebianHandler.CONTENT_TYPE);
		}
		ProxyService.Response response = this.services.proxy().open(remote, uri, Map.of());
		if (response == null) {
			return false;
		}
		StoredBlob blob;
		try (response) {
			blob = this.services.artifacts().upload(response.body());
		} catch (IOException | HttpError e) {
			LOGGER.warn("Failed to fetch {} from the upstream of {}: {}", path, repository.name(), e.getMessage());
			return false;
		}
		if (blob.size() != expected.size() || !blob.sha256().equals(expected.sha256())) {
			this.services.artifacts().releaseBlobs(List.of(PathRepositoryHandler.fakeFile(repository, blob)));
			throw HttpError.of(502, "Upstream package " + path + " does not match the hash of its Packages index");
		}
		RemoteContent.CachedVersion version = null;
		try (InputStream input = this.services.artifacts().blobStore().open(blob.sha256())) {
			Control control = DebianPackage.readControl(input);
			String name = control.get("Package");
			String number = control.get("Version");
			String architecture = control.get("Architecture");
			if (name != null && number != null && architecture != null) {
				version = new RemoteContent.CachedVersion(name, number, DebianHandler.versionMetadata(control), DebianHandler.fileMetadata(null, expected.component(), architecture, control));
			}
		} catch (IOException e) {
			LOGGER.info("Caching {} of {} without a version, its control file can not be read: {}", path, repository.name(), e.getMessage());
		}
		RemoteContent.RemoteFile file = this.remoteContent.store(repository, path, blob, DebianHandler.CONTENT_TYPE, version);
		this.remoteContent.serve(ctx, file, DebianHandler.CONTENT_TYPE);
		return true;
	}

	/**
	 * Finds the hash of a pool file in the cached {@code Packages} indexes of the stored releases of a remote repository.<br>
	 * The file name names the architecture and the pool path of the Debian archive the component ({@code pool/{component}/...}), so only the matching indexes are read.
	 * A path whose second segment is no component of a release, as in the pool of a local repository of this server, is searched in every component.<br>
	 *
	 * @return The hash, null if no cached index lists the file
	 */
	@Nullable
	private PoolHash poolHash(@NonNull RepositoryEntity repository, @NonNull String path) throws Exception {
		List<String> segments = List.of(path.split("/"));
		String architecture = architecture(segments.getLast());
		Set<String> distributions = new TreeSet<>();
		for (String key : this.services.repositories().remoteMetadataKeys(repository.name(), "dists/")) {
			if (key.endsWith("/InRelease") || key.endsWith("/Release")) {
				distributions.add(key.substring("dists/".length(), key.lastIndexOf('/')));
			}
		}
		for (String distribution : distributions) {
			DebianIndex.Release release = this.storedRelease(repository, distribution);
			if (release == null) {
				continue;
			}
			String component = segments.size() > 2 && release.components().contains(segments.get(1)) ? segments.get(1) : null;
			// The compressions of an index list the same files, only one of them is read, keyed by the uncompressed index so every compression finds it
			Map<String, List<DebianIndex.Entry>> variants = new LinkedHashMap<>();
			for (DebianIndex.Entry entry : release.entries().values()) {
				String[] parts = entry.path().split("/");
				if (parts.length != 3 || !parts[1].startsWith("binary-") || !parts[2].startsWith("Packages") || entry.sha256() == null) {
					continue;
				}
				String indexArchitecture = parts[1].substring("binary-".length());
				if ((component != null && !component.equals(parts[0])) || (architecture != null && !"all".equals(architecture) && !architecture.equals(indexArchitecture) && !"all".equals(indexArchitecture))) {
					continue;
				}
				variants.computeIfAbsent(parts[0] + "/" + parts[1], _ -> new ArrayList<>()).add(entry);
			}
			for (Map.Entry<String, List<DebianIndex.Entry>> index : variants.entrySet()) {
				String key = index.getValue().stream().filter(entry -> entry.path().endsWith("/Packages")).map(DebianIndex.Entry::sha256).findFirst()
					.orElse(index.getValue().getFirst().sha256());
				Map<String, PoolHash> hashes = this.cachedPoolIndex(repository, key);
				for (int i = 0; hashes == null && i < index.getValue().size(); i++) {
					DebianIndex.Entry entry = index.getValue().get(i);
					FileEntity cached = this.services.artifacts().get(repository.name(), "dists/" + distribution + "/" + entry.directory() + "/by-hash/SHA256/" + entry.sha256());
					if (cached != null) {
						hashes = this.poolIndex(repository, key, entry, cached);
					}
				}
				PoolHash hash = hashes == null ? null : hashes.get(path);
				if (hash != null) {
					return new PoolHash(hash.sha256(), hash.size(), index.getKey().substring(0, index.getKey().indexOf('/')));
				}
			}
		}
		return null;
	}

	/**
	 * Returns the {@code Release} stored for a distribution without asking the upstream, null if none is stored.<br>
	 */
	private DebianIndex.@Nullable Release storedRelease(@NonNull RepositoryEntity repository, @NonNull String distribution) throws SqlException {
		RemoteMetadataEntity inRelease = this.services.repositories().remoteMetadata(repository.name(), "dists/" + distribution + "/InRelease");
		try {
			if (inRelease != null) {
				return DebianIndex.parseRelease(OpenPgpVerifier.clearSignedText(inRelease.content()));
			}
		} catch (IllegalArgumentException ignored) {}
		RemoteMetadataEntity release = this.services.repositories().remoteMetadata(repository.name(), "dists/" + distribution + "/Release");
		return release == null ? null : DebianIndex.parseRelease(release.content());
	}

	/**
	 * Returns the hashes of the files a cached {@code Packages} index lists by their pool path, parsed once and kept for the next downloads.<br>
	 *
	 * @param key The sha256 of the uncompressed index, the same for every compression of it
	 */
	@NonNull
	private Map<String, PoolHash> poolIndex(@NonNull RepositoryEntity repository, @NonNull String key, DebianIndex.@NonNull Entry entry, @NonNull FileEntity file) throws IOException {
		Map<String, PoolHash> parsed = new HashMap<>();
		try (InputStream input = DebianIndex.decompress(entry.path(), this.services.artifacts().blobStore().open(file.sha256()))) {
			DebianIndex.paragraphs(input, paragraph -> {
				String filename = DebianIndex.field(paragraph, "Filename");
				String sha256 = DebianIndex.field(paragraph, "SHA256");
				String size = DebianIndex.field(paragraph, "Size");
				if (filename != null && sha256 != null && size != null) {
					try {
						parsed.put(filename, new PoolHash(sha256.toLowerCase(Locale.ROOT), Long.parseLong(size), ""));
					} catch (NumberFormatException ignored) {}
				}
			});
		}
		synchronized (this.poolIndexes) {
			Map<String, PoolHash> previous = this.poolIndexes.put(repository.name() + "\0" + key, parsed);
			this.poolEntries += parsed.size() - (previous == null ? 0 : previous.size());
			// The least recently used indexes are dropped until the kept files fit, the index just parsed is always kept
			Iterator<Map.Entry<String, Map<String, PoolHash>>> eldest = this.poolIndexes.entrySet().iterator();
			while (this.poolEntries > MAX_POOL_ENTRIES && this.poolIndexes.size() > 1) {
				this.poolEntries -= eldest.next().getValue().size();
				eldest.remove();
			}
		}
		return parsed;
	}
	
	/**
	 * The parsed index of the repository with the sha256 of the uncompressed index, null if it is not kept.<br>
	 */
	private Map<String, PoolHash> cachedPoolIndex(@NonNull RepositoryEntity repository, @NonNull String sha256) {
		synchronized (this.poolIndexes) {
			return this.poolIndexes.get(repository.name() + "\0" + sha256);
		}
	}

	/**
	 * The {@code Release} of a distribution of the upstream.<br>
	 *
	 * @param text The signed text of the release
	 * @param inRelease The {@code InRelease} of the upstream as it was fetched, null if the upstream has none
	 * @param verified Whether the release was verified against the upstream key, it is then signed again with the key of this server
	 */
	record UpstreamRelease(@NonNull String text, DebianIndex.@NonNull Release index, @Nullable String inRelease, boolean verified) {}

	/**
	 * A {@code Release} signed with the key of this server.<br>
	 *
	 * @param hash The SHA-256 of the signed text
	 * @param date The time of the signatures
	 */
	private record Signed(@NonNull String hash, @NonNull Instant date, byte @NonNull [] inRelease, byte @NonNull [] releaseGpg) {}

	/**
	 * The last {@code Release} seen for a distribution, its indexes are kept when the upstream publishes the next one.<br>
	 */
	private record Seen(@NonNull String hash, @NonNull Set<String> hashes) {}

	/**
	 * The hash and the size of a pool file as its {@code Packages} index lists them.<br>
	 *
	 * @param component The component of the index that lists the file
	 */
	private record PoolHash(@NonNull String sha256, long size, @NonNull String component) {}
}
