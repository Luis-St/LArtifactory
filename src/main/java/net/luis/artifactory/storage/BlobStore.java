package net.luis.artifactory.storage;

import com.google.common.util.concurrent.Striped;
import net.luis.artifactory.database.entity.BlobDeletionEntity;
import net.luis.artifactory.database.entity.BlobEntity;
import net.luis.artifactory.http.HttpError;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.Lock;
import java.util.stream.Stream;

/**
 * Content addressable blob storage in one or more {@link StorageBackend storage locations}.<br>
 * Blobs are stored by their sha256 digest, identical uploads share the same blob.
 * The {@link BlobIndex} records the location of every blob, new blobs are written to the {@linkplain BlobLocations#writeTarget() write target}.<br>
 * <p>
 *     A stored blob is only referenced once the database row of its file is committed, which happens after {@link #store(InputStream)} returned.
 *     To not delete a blob that a concurrent upload of the same content is about to reference, storing a blob refreshes its {@code stored_at}
 *     and unreferenced blobs are only deleted once they were not stored for the orphan grace period. Both happen under a lock per digest,
 *     which also covers moving a blob to another location. Blobs that were skipped because of the grace period are removed later by
 *     {@link #sweepOrphans(ReferenceCheck)}.
 * </p>
 * <p>
 *     Temporary files are always local, in the temporary directory. A blob of a remote location is downloaded there when a reader
 *     needs a local file, see {@link #withLocalFile(String, PathFunction)}.
 *     A backup reads the blobs its database snapshot references, and an import stores many blobs long before it commits the rows that reference them.
 *     Both {@linkplain #hold() hold} the deletion of unreferenced blobs while they run, so neither a blob of the snapshot nor a blob of the import is deleted under them,
 *     the blobs skipped meanwhile are removed by the next sweep.
 * </p>
 */
public class BlobStore implements LocalBlobs {

	private static final Logger LOGGER = LoggerFactory.getLogger(BlobStore.class);
	private static final HexFormat HEX = HexFormat.of();
	private static final int BUFFER_SIZE = 64 * 1024;
	private static final int DELETION_BATCH_SIZE = 500;
	/**
	 * The unreferenced blobs the orphan sweep reads with one query.<br>
	 */
	private static final int ORPHAN_BATCH_SIZE = 500;
	/**
	 * The minimum age of a temporary file of an upload before the full sweep deletes it as a leftover of a crash.<br>
	 * A day is far beyond any upload or copy of a blob, an upload of the maximum size over a slow link takes hours at most,
	 * and a migration that takes longer is protected anyway, because its uploads are tracked while they run.<br>
	 */
	public static final Duration PART_MIN_AGE = Duration.ofHours(24);
	private final BlobIndex index;
	private final BlobLocations locations;
	private final Path tempRoot;
	private final long maxSize;
	private final Duration orphanGracePeriod;
	private final Striped<Lock> locks = Striped.lock(1024);
	private final Set<Path> activeTemporaryFiles = ConcurrentHashMap.newKeySet();
	/**
	 * The uploads of migrations that are copied or verified right now, by location and digest, with their count.<br>
	 */
	private final Map<String, Integer> activeParts = new ConcurrentHashMap<>();
	/**
	 * How long a hold lasts at most if its owner names no deadline.<br>
	 */
	public static final Duration DEFAULT_HOLD_DEADLINE = Duration.ofDays(2);
	private final Set<Hold> holds = ConcurrentHashMap.newKeySet();

	/**
	 * @param tempRoot The local directory of temporary files
	 * @param maxSize The maximum size of a blob
	 * @param orphanGracePeriod How long an unreferenced blob is kept after it was stored, and how long the source copy of a moved blob is kept
	 */
	public BlobStore(@NonNull BlobIndex index, @NonNull BlobLocations locations, @NonNull Path tempRoot, long maxSize, @NonNull Duration orphanGracePeriod) {
		this.index = Objects.requireNonNull(index, "Index must not be null");
		this.locations = Objects.requireNonNull(locations, "Locations must not be null");
		this.tempRoot = Objects.requireNonNull(tempRoot, "Temporary directory must not be null").toAbsolutePath().normalize();
		this.maxSize = maxSize;
		this.orphanGracePeriod = Objects.requireNonNull(orphanGracePeriod, "Orphan grace period must not be null");
		try {
			Files.createDirectories(this.tempRoot);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to create the temporary directory " + this.tempRoot, e);
		}
		LOGGER.info("Blob storage initialized, temporary files in {}", this.tempRoot);
	}

	@NonNull
	private static MessageDigest digest(@NonNull String algorithm) {
		try {
			return MessageDigest.getInstance(algorithm);
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Missing digest algorithm " + algorithm, e);
		}
	}

	@NonNull
	public static String sha256Hex(@NonNull String value) {
		return HEX.formatHex(digest("SHA-256").digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
	}

	private static void requireDigest(@NonNull String sha256) {
		if (!StorageBackend.isDigest(sha256)) {
			throw new IllegalArgumentException("Invalid sha256: " + sha256);
		}
	}

	/**
	 * Turns an unreachable location into a {@code 503} of the request that needed its content.<br>
	 */
	@NonNull
	private HttpError unavailable(@NonNull String location, @NonNull StorageUnavailableException e) {
		LOGGER.warn("Storage location {} is unavailable: {}", this.locations.name(location), e.getMessage());
		return HttpError.of(503, "The storage location " + this.locations.name(location) + " is unavailable, retry later");
	}

	/**
	 * Copies the stream into the file and returns the sha256 digest of the copied content.<br>
	 */
	@NonNull
	private static String copy(@NonNull InputStream input, @NonNull Path file) throws IOException {
		MessageDigest sha256 = digest("SHA-256");
		try (InputStream source = input; OutputStream output = Files.newOutputStream(file)) {
			byte[] buffer = new byte[BUFFER_SIZE];
			int read;
			while ((read = source.read(buffer)) != -1) {
				sha256.update(buffer, 0, read);
				output.write(buffer, 0, read);
			}
		}
		return HEX.formatHex(sha256.digest());
	}

	@NonNull
	private static String hash(@NonNull InputStream input) throws IOException {
		MessageDigest sha256 = digest("SHA-256");
		try (InputStream source = input) {
			byte[] buffer = new byte[BUFFER_SIZE];
			int read;
			while ((read = source.read(buffer)) != -1) {
				sha256.update(buffer, 0, read);
			}
		}
		return HEX.formatHex(sha256.digest());
	}

	public long maxSize() {
		return this.maxSize;
	}

	@NonNull
	public Path temporaryDirectory() {
		return this.tempRoot;
	}

	@NonNull
	public BlobIndex index() {
		return this.index;
	}

	@NonNull
	public StoredBlob store(@NonNull InputStream input) throws IOException {
		return this.store(input, null);
	}
	
	/**
	 * Stores content like {@link #store(InputStream)}, but content with the expected digest replaces the stored blob of that digest,
	 * e.g. a blob whose content was damaged on disk with the content fetched from the upstream again.<br>
	 * Content with another digest is stored as a new blob, the damaged blob is kept.<br>
	 *
	 * @param expected The digest of the blob to replace
	 */
	@NonNull
	public StoredBlob restore(@NonNull InputStream input, @NonNull String expected) throws IOException {
		return this.store(input, Objects.requireNonNull(expected, "Expected digest must not be null"));
	}
	
	/**
	 * Replaces a stored blob with content of an imported archive that has to have the given digest, e.g. a blob the integrity check found damaged.<br>
	 * The maximum upload size does not apply, as for {@link #storeVerified}.<br>
	 *
	 * @return The stored blob, null if the content has another digest, the stored blob is kept then
	 */
	@Nullable
	public StoredBlob restoreVerified(@NonNull InputStream input, @NonNull String expected) throws IOException {
		Objects.requireNonNull(expected, "Expected digest must not be null");
		return this.store(input, expected, expected, Long.MAX_VALUE);
	}
	
	/**
	 * Stores content of an imported archive that has to have the given digest, content with another digest is discarded instead of stored.<br>
	 * The maximum upload size does not apply, the content was accepted by the server it was exported from.<br>
	 * The caller {@linkplain #hold() holds} the deletion of blobs, so the blob survives until the import committed the rows that reference it.<br>
	 *
	 * @return The stored blob, null if the content has another digest
	 */
	@Nullable
	public StoredBlob storeVerified(@NonNull InputStream input, @NonNull String expected) throws IOException {
		Objects.requireNonNull(expected, "Expected digest must not be null");
		return this.store(input, null, expected, Long.MAX_VALUE);
	}
	
	/**
	 * Holds the deletion of every blob until the returned hold is closed, unreferenced blobs are kept meanwhile and removed by a later sweep.<br>
	 * A hold is cheap and per store, not per blob, so a backup of millions of blobs needs no memory for them.<br>
	 * The hold ends at {@link #DEFAULT_HOLD_DEADLINE} even if it is never closed.<br>
	 */
	@NonNull
	public Hold hold() {
		return this.hold("hold", DEFAULT_HOLD_DEADLINE);
	}
	
	/**
	 * Holds the deletion of every blob until the returned hold is closed or its deadline passed.<br>
	 * A hold that is never closed, e.g. of a hung export, would keep every unreferenced blob until the server restarts,
	 * so a hold past its deadline is logged once and no longer holds anything.<br>
	 *
	 * @param purpose What holds the blobs, for the log
	 * @param deadline How long the hold lasts at most, longer than the operation is expected to take
	 */
	@NonNull
	public Hold hold(@NonNull String purpose, @NonNull Duration deadline) {
		Hold hold = new Hold(this.holds, purpose, Instant.now().plus(deadline));
		this.holds.add(hold);
		return hold;
	}
	
	/**
	 * Whether a hold is open, holds past their deadline are logged and dropped.<br>
	 */
	private boolean held() {
		Instant now = Instant.now();
		boolean held = false;
		for (Hold hold : this.holds) {
			if (hold.deadline.isBefore(now)) {
				if (this.holds.remove(hold)) {
					LOGGER.warn("The blob hold of {} was not closed before its deadline {}, the deletion of unreferenced blobs continues", hold.purpose, hold.deadline);
				}
			} else {
				held = true;
			}
		}
		return held;
	}
	
	@NonNull
	private StoredBlob store(@NonNull InputStream input, @Nullable String replace) throws IOException {
		return Objects.requireNonNull(this.store(input, replace, null, this.maxSize));
	}
	
	@Nullable
	private StoredBlob store(@NonNull InputStream input, @Nullable String replace, @Nullable String expected, long maxSize) throws IOException {
		Objects.requireNonNull(input, "Input must not be null");

		MessageDigest sha256 = digest("SHA-256");
		MessageDigest sha1 = digest("SHA-1");
		MessageDigest md5 = digest("MD5");
		MessageDigest sha512 = digest("SHA-512");

		Path temp = this.createTemporaryFile("upload-");
		long size = 0;
		try {
			try (OutputStream output = Files.newOutputStream(temp)) {
				byte[] buffer = new byte[BUFFER_SIZE];
				int read;
				while ((read = input.read(buffer)) != -1) {
					size += read;
					if (size > maxSize) {
						throw HttpError.payloadTooLarge();
					}
					sha256.update(buffer, 0, read);
					sha1.update(buffer, 0, read);
					md5.update(buffer, 0, read);
					sha512.update(buffer, 0, read);
					output.write(buffer, 0, read);
				}
			}

			StoredBlob blob = new StoredBlob(HEX.formatHex(sha256.digest()), HEX.formatHex(sha1.digest()), HEX.formatHex(md5.digest()), HEX.formatHex(sha512.digest()), size);
			if (expected != null && !expected.equals(blob.sha256())) {
				return null;
			}
			this.storeFile(temp, blob.sha256(), size, blob.sha256().equals(replace));
			return blob;
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	@NonNull
	public StoredBlob store(byte @NonNull [] data) throws IOException {
		return this.store(new ByteArrayInputStream(data));
	}

	/**
	 * Stores a hashed temporary file in the write target, unless the content is stored already.<br>
	 *
	 * @param replace Whether the content replaces the stored content of the blob in the location it is recorded in, e.g. content that was damaged there
	 */
	private void storeFile(@NonNull Path temp, @NonNull String sha256, long size, boolean replace) throws IOException {
		Lock lock = this.locks.get(sha256);
		lock.lock();
		try {
			Instant now = Instant.now();
			BlobEntity existing = this.index.find(sha256);
			if (existing != null && replace) {
				this.replace(temp, existing, size, now);
				return;
			}
			if (existing != null) {
				try {
					if (this.locations.backend(existing.location()).exists(sha256)) {
						// Restart the grace period, the existing blob is about to be referenced by this upload
						this.index.touch(sha256, now);
						return;
					}
					LOGGER.warn("Blob {} is missing from storage location {}, it is stored again", sha256, this.locations.name(existing.location()));
				} catch (StorageUnavailableException e) {
					// The content is stored again in the write target, the copy in the unreachable location becomes a stray copy that the sweep removes
					LOGGER.warn("Storage location {} of blob {} is unavailable, the blob is stored again: {}", this.locations.name(existing.location()), sha256, e.getMessage());
				}
			}
			String target = this.locations.writeTarget();
			try {
				this.locations.backend(target).store(temp, sha256);
			} catch (StorageUnavailableException e) {
				throw this.unavailable(target, e);
			}
			this.index.put(new BlobEntity(sha256, target, size, now));
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Overwrites the content of a recorded blob in its location, the content is uploaded under a temporary name and renamed over the stored content,
	 * so a reader never sees a half written blob. Called under the lock of the blob, which keeps the full sweep from deleting the temporary name.<br>
	 */
	private void replace(@NonNull Path temp, @NonNull BlobEntity existing, long size, @NonNull Instant now) throws IOException {
		try {
			StorageBackend backend = this.locations.backend(existing.location());
			String part = backend.upload(temp, existing.sha256());
			boolean committed = false;
			try {
				backend.commit(part, existing.sha256());
				committed = true;
			} finally {
				if (!committed) {
					backend.discard(part);
				}
			}
		} catch (StorageUnavailableException e) {
			throw this.unavailable(existing.location(), e);
		}
		this.index.put(new BlobEntity(existing.sha256(), existing.location(), size, now));
	}

	/**
	 * Creates an empty file in the temporary directory, it is deleted by {@link #cleanTemporaryFiles(Duration)} once it was not modified for a while.<br>
	 */
	@NonNull
	public Path createTemporaryFile(@NonNull String prefix) throws IOException {
		Files.createDirectories(this.tempRoot);
		return Files.createTempFile(this.tempRoot, prefix, ".tmp");
	}

	/**
	 * Marks a temporary file as in use, e.g. the file of an open OCI upload session, clearing the temporary directory skips it.<br>
	 */
	public void retainTemporaryFile(@NonNull Path file) {
		this.activeTemporaryFiles.add(file.toAbsolutePath().normalize());
	}

	public void releaseTemporaryFile(@NonNull Path file) {
		this.activeTemporaryFiles.remove(file.toAbsolutePath().normalize());
	}

	public boolean exists(@NonNull String sha256) throws IOException {
		requireDigest(sha256);
		BlobEntity blob = this.index.find(sha256);
		if (blob == null) {
			return false;
		}
		try {
			return this.locations.backend(blob.location()).exists(sha256);
		} catch (StorageUnavailableException e) {
			throw this.unavailable(blob.location(), e);
		}
	}

	@NonNull
	private BlobEntity require(@NonNull String sha256) throws IOException {
		requireDigest(sha256);
		BlobEntity blob = this.index.find(sha256);
		if (blob == null) {
			throw new NoSuchFileException(sha256, null, "The blob is not stored");
		}
		return blob;
	}
	
	@Override
	public @NonNull InputStream open(@NonNull String sha256) throws IOException {
		return this.open(sha256, 0);
	}

	/**
	 * Opens the content of a blob from an offset on, a range request does not read the bytes before it.<br>
	 *
	 * @throws HttpError 503 if the location of the blob can not be reached
	 */
	@NonNull
	public InputStream open(@NonNull String sha256, long offset) throws IOException {
		BlobEntity blob = this.require(sha256);
		try {
			return this.locations.backend(blob.location()).open(sha256, offset);
		} catch (StorageUnavailableException e) {
			throw this.unavailable(blob.location(), e);
		}
	}

	public byte @NonNull [] read(@NonNull String sha256) throws IOException {
		try (InputStream input = this.open(sha256)) {
			return input.readAllBytes();
		}
	}

	@Override
	public <T, X extends Exception> T withLocalFile(@NonNull String sha256, @NonNull PathFunction<T, X> function) throws IOException, X {
		BlobEntity blob = this.require(sha256);
		StorageBackend backend;
		try {
			backend = this.locations.backend(blob.location());
			Path local = backend.localFile(sha256);
			if (local != null) {
				if (!Files.exists(local) && !backend.exists(sha256)) {
					throw new NoSuchFileException(local.toString());
				}
				return function.apply(local);
			}
		} catch (StorageUnavailableException e) {
			throw this.unavailable(blob.location(), e);
		}
		Path temp = this.createTemporaryFile("blob-");
		try {
			try {
				copy(backend.open(sha256), temp);
			} catch (StorageUnavailableException e) {
				throw this.unavailable(blob.location(), e);
			}
			return function.apply(temp);
		} finally {
			Files.deleteIfExists(temp);
		}
	}

	/**
	 * Deletes the blob if it is not referenced, was not stored within the orphan grace period and no {@linkplain #hold() hold} is open.<br>
	 *
	 * @return true if the blob was deleted
	 */
	public <X extends Exception> boolean deleteIfUnreferenced(@NonNull String sha256, @NonNull ReferenceCheck<X> check) throws X {
		requireDigest(sha256);
		Lock lock = this.locks.get(sha256);
		lock.lock();
		try {
			BlobEntity blob = this.index.find(sha256);
			if (blob == null || this.held() || this.withinGracePeriod(blob.storedAt()) || check.isReferenced(sha256)) {
				return false;
			}
			this.locations.backend(blob.location()).delete(sha256);
			this.index.remove(sha256);
			return true;
		} catch (IOException e) {
			LOGGER.warn("Failed to delete blob {}: {}", sha256, e.getMessage());
			return false;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Deletes the blobs that no file references and that were not stored within the orphan grace period, in every location.<br>
	 * The orphans are found in the database alone and nothing is listed, so the sweep stays cheap for a remote location with many blobs.
	 * Content without a record, stray copies, missing blobs and leftover temporary files are only found by listing a location, see {@link #sweepPrefix}.
	 * A location that can not be reached or does not hold its own marker is skipped and named in the result.<br>
	 */
	@NonNull
	public <X extends Exception> SweepResult sweepOrphans(@NonNull ReferenceCheck<X> check) throws X {
		int deleted = 0;
		List<String> unreachable = new ArrayList<>();
		for (String location : this.locations.locations()) {
			try {
				this.locations.requireDeletable(location);
				deleted += this.sweepOrphans(location, check);
			} catch (IOException e) {
				LOGGER.warn("Skipped storage location {} while sweeping orphaned blobs: {}", this.locations.name(location), e.getMessage());
				unreachable.add(this.locations.name(location) + " (" + e.getMessage() + ")");
			}
		}
		return new SweepResult(deleted, unreachable);
	}
	
	/**
	 * Deletes the unreferenced blobs of one location page by page.<br>
	 *
	 * @throws IOException If the location became unreachable or the index failed, the blobs deleted so far stay deleted
	 */
	private <X extends Exception> int sweepOrphans(@NonNull String location, @NonNull ReferenceCheck<X> check) throws X, IOException {
		int deleted = 0;
		String after = null;
		while (true) {
			List<String> page = this.index.unreferenced(location, Instant.now().minus(this.orphanGracePeriod), after, ORPHAN_BATCH_SIZE);
			if (page.isEmpty()) {
				return deleted;
			}
			for (String sha256 : page) {
				try {
					if (this.deleteOrphan(location, sha256, check)) {
						deleted++;
					}
				} catch (StorageUnavailableException e) {
					throw e;
				} catch (IOException e) {
					LOGGER.warn("Failed to delete the orphaned blob {} in storage location {}: {}", sha256, this.locations.name(location), e.getMessage());
				}
			}
			after = page.getLast();
		}
	}
	
	/**
	 * Deletes a blob the query found unreferenced, after checking again under its lock that it is still recorded in the location, old enough and unreferenced.<br>
	 */
	private <X extends Exception> boolean deleteOrphan(@NonNull String location, @NonNull String sha256, @NonNull ReferenceCheck<X> check) throws X, IOException {
		Lock lock = this.locks.get(sha256);
		lock.lock();
		try {
			BlobEntity blob = this.index.find(sha256);
			// Stored again, moved or referenced since the query, each of them keeps the blob
			if (blob == null || !blob.location().equals(location) || this.held() || this.withinGracePeriod(blob.storedAt()) || check.isReferenced(sha256)) {
				return false;
			}
			this.locations.backend(location).delete(sha256);
			this.index.remove(sha256);
			return true;
		} finally {
			lock.unlock();
		}
	}
	
	/**
	 * Lists one prefix directory {@code blobs/ab} of a location and compares it with the index, the unit of the full sweep.<br>
	 * Content without a record is deleted if no file references it and its record is restored otherwise, a stray copy of a blob recorded in another
	 * location is deleted if that location holds the content, the blobs recorded in the location but missing from it are counted
	 * and temporary files of uploads older than the minimum age are deleted unless a migration in this process still writes or verifies them.
	 * The marker of the location is read again before, like before every deletion.<br>
	 *
	 * @param partMinAge The minimum age of a deleted temporary file of an upload, see {@link #PART_MIN_AGE}
	 * @throws IOException If the location can not be reached or does not hold its own marker, the prefix is swept again by the next run then
	 */
	@NonNull
	public <X extends Exception> PrefixResult sweepPrefix(@NonNull String location, @NonNull String prefix, @NonNull ReferenceCheck<X> check, @NonNull Duration partMinAge) throws X, IOException {
		StorageBackend.requirePrefix(prefix);
		this.locations.requireDeletable(location);
		StorageBackend backend = this.locations.backend(location);
		PrefixListing listing = backend.list(prefix);
		int deleted = 0;
		Set<String> listed = new HashSet<>();
		for (StoredObject object : listing.blobs()) {
			listed.add(object.sha256());
			try {
				if (this.sweep(location, object, check)) {
					deleted++;
				}
			} catch (StorageUnavailableException e) {
				throw e;
			} catch (IOException e) {
				LOGGER.warn("Failed to sweep blob {} in storage location {}: {}", object.sha256(), this.locations.name(location), e.getMessage());
			}
		}
		long missing = this.countMissing(location, prefix, listed, backend);
		if (missing > 0) {
			LOGGER.warn("{} blobs with the prefix {} recorded in storage location {} are missing from it", missing, prefix, this.locations.name(location));
		}
		int parts = 0;
		Instant threshold = Instant.now().minus(partMinAge);
		for (PrefixListing.Part part : listing.parts()) {
			if (part.modified().isBefore(threshold) && this.deletePart(location, part)) {
				parts++;
			}
		}
		return new PrefixResult(deleted, missing, parts);
	}
	
	/**
	 * Counts the blobs of a prefix recorded in the location that the listing did not find.<br>
	 * A blob that was stored or moved into the location while it was listed is not part of the listing, so every candidate is looked up once more
	 * before it counts, which costs one request per missing blob and none for the others.<br>
	 */
	private long countMissing(@NonNull String location, @NonNull String prefix, @NonNull Set<String> listed, @NonNull StorageBackend backend) throws IOException {
		long missing = 0;
		// The prefix itself sorts before every digest that starts with it
		String after = prefix;
		Instant threshold = Instant.now().minus(this.orphanGracePeriod);
		while (true) {
			List<BlobEntity> page = this.index.list(location, after, 1000);
			for (BlobEntity blob : page) {
				if (!blob.sha256().startsWith(prefix)) {
					return missing;
				}
				if (!listed.contains(blob.sha256()) && blob.storedAt().isBefore(threshold) && !backend.exists(blob.sha256())) {
					missing++;
				}
			}
			if (page.isEmpty()) {
				return missing;
			}
			after = page.getLast().sha256();
		}
	}
	
	/**
	 * Deletes a leftover temporary file of an upload under the lock of its blob, so a store of the same content that is writing it right now keeps it.<br>
	 * A migration copies without the lock, its uploads are tracked while they run and skipped.<br>
	 */
	private boolean deletePart(@NonNull String location, PrefixListing.@NonNull Part part) throws IOException {
		Lock lock = this.locks.get(part.sha256());
		lock.lock();
		try {
			if (this.activeParts.containsKey(partKey(location, part.sha256()))) {
				return false;
			}
			return this.locations.backend(location).deletePart(part.part());
		} catch (StorageUnavailableException e) {
			throw e;
		} catch (IOException e) {
			LOGGER.warn("Failed to delete the temporary file {} in storage location {}: {}", part.part(), this.locations.name(location), e.getMessage());
			return false;
		} finally {
			lock.unlock();
		}
	}
	
	@NonNull
	private static String partKey(@NonNull String location, @NonNull String sha256) {
		return location + "/" + sha256;
	}

	/**
	 * Deletes a listed object of a location if it is an orphan or a stray copy of a blob recorded in another location.<br>
	 */
	private <X extends Exception> boolean sweep(@NonNull String location, @NonNull StoredObject object, @NonNull ReferenceCheck<X> check) throws X, IOException {
		String sha256 = object.sha256();
		Lock lock = this.locks.get(sha256);
		lock.lock();
		try {
			BlobEntity blob = this.index.find(sha256);
			if (blob != null && blob.location().equals(location)) {
				if (this.held() || this.withinGracePeriod(blob.storedAt()) || check.isReferenced(sha256)) {
					return false;
				}
				this.locations.backend(location).delete(sha256);
				this.index.remove(sha256);
				return true;
			}
			// The source copy of a migrated blob is deleted once it is due, a fresh copy may be a migration in progress
			if (this.index.deletionPending(sha256, location) || this.withinGracePeriod(object.modified())) {
				return false;
			}
			if (blob == null) {
				if (check.isReferenced(sha256)) {
					// Referenced but not recorded, the record is restored instead of deleting the content
					this.index.put(new BlobEntity(sha256, location, object.size(), Instant.now()));
					return false;
				}
				return this.locations.backend(location).delete(sha256);
			}
			// A stray copy, it is only deleted if the recorded location really holds the content
			boolean recorded;
			try {
				recorded = this.locations.backend(blob.location()).exists(sha256);
			} catch (StorageUnavailableException e) {
				return false;
			}
			if (!recorded) {
				LOGGER.warn("Blob {} is missing from storage location {}, the copy in {} is used instead", sha256, this.locations.name(blob.location()), this.locations.name(location));
				this.index.move(sha256, blob.location(), location);
				return false;
			}
			return this.locations.backend(location).delete(sha256);
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Moves a blob from one location to another: the content is copied and optionally read back and compared with its digest under a temporary name
	 * without holding the lock of the blob, so uploads and deletions of the blob do not wait for a slow copy. Under the lock the blob is checked to be
	 * still recorded in the source, the copy is renamed to its final name and the blob is recorded in the target, otherwise the copy is discarded.
	 * The source copy is deleted once the delay passed, a reader may have opened it just before.<br>
	 *
	 * @param deleteAfter The delay of the deletion of the source copy, zero to delete it right away
	 * @param limiter Limits the bandwidth of the copy, null for no limit
	 * @return The size of the moved blob, -1 if the blob is not (any more) in the source location
	 * @throws IOException If the copy failed or does not match the digest, the blob then stays in the source location
	 */
	public long move(@NonNull String sha256, @NonNull String source, @NonNull String target, boolean verify, @NonNull Duration deleteAfter, @Nullable BandwidthLimiter limiter) throws IOException {
		requireDigest(sha256);
		BlobEntity before = this.index.find(sha256);
		if (before == null || !before.location().equals(source)) {
			return -1;
		}
		StorageBackend from = this.locations.backend(source);
		StorageBackend to = this.locations.backend(target);
		// The full sweep must not delete the temporary file of this copy, it may take longer than the minimum age of a leftover temporary file
		String key = partKey(target, sha256);
		this.activeParts.merge(key, 1, Integer::sum);
		try {
			return this.copyAndCommit(sha256, source, target, from, to, verify, deleteAfter, limiter);
		} finally {
			this.activeParts.computeIfPresent(key, (_, count) -> count <= 1 ? null : count - 1);
		}
	}
	
	/**
	 * Copies, verifies and commits a blob for {@link #move}, while its upload is tracked as active.<br>
	 */
	private long copyAndCommit(@NonNull String sha256, @NonNull String source, @NonNull String target, @NonNull StorageBackend from, @NonNull StorageBackend to, boolean verify,
					  @NonNull Duration deleteAfter, @Nullable BandwidthLimiter limiter) throws IOException {
		String part;
		Path temp = this.createTemporaryFile("migrate-");
		try {
			InputStream input = from.open(sha256);
			String copied = copy(limiter == null ? input : limiter.limit(input), temp);
			if (!copied.equals(sha256)) {
				throw new IOException("The content of blob " + sha256 + " in " + this.locations.name(source) + " has the digest " + copied);
			}
			part = to.upload(temp, sha256);
		} finally {
			Files.deleteIfExists(temp);
		}
		boolean committed = false;
		try {
			if (verify) {
				String stored = hash(limiter == null ? to.openPart(part) : limiter.limit(to.openPart(part)));
				if (!stored.equals(sha256)) {
					throw new IOException("The copy of blob " + sha256 + " in " + this.locations.name(target) + " has the digest " + stored);
				}
			}
			Lock lock = this.locks.get(sha256);
			lock.lock();
			try {
				// Deleted or moved while it was copied, the copy is discarded
				BlobEntity blob = this.index.find(sha256);
				if (blob == null || !blob.location().equals(source)) {
					return -1;
				}
				to.commit(part, sha256);
				committed = true;
				if (!this.index.move(sha256, source, target)) {
					return -1;
				}
				if (deleteAfter.isZero()) {
					from.delete(sha256);
				} else {
					this.index.scheduleDeletion(sha256, source, Instant.now().plus(deleteAfter));
				}
				return blob.size();
			} finally {
				lock.unlock();
			}
		} finally {
			if (!committed) {
				to.discard(part);
			}
		}
	}
	
	/**
	 * Deletes the copies of blobs whose deletion is due, the source copies of migrated blobs.<br>
	 * A copy in a location that can not be reached is deleted on a later call.<br>
	 *
	 * @return The number of deleted copies
	 */
	public int processDeletions() {
		int deleted = 0;
		List<BlobDeletionEntity> due;
		try {
			due = this.index.dueDeletions(Instant.now(), DELETION_BATCH_SIZE);
		} catch (IOException e) {
			LOGGER.warn("Failed to list the due deletions of blob copies", e);
			return 0;
		}
		Map<String, Boolean> deletable = new HashMap<>();
		for (BlobDeletionEntity deletion : due) {
			// The marker of a location is checked once per call, a location that does not hold its own marker keeps its copies until it does
			boolean allowed = deletable.computeIfAbsent(deletion.location(), location -> {
				try {
					this.locations.requireDeletable(location);
					return true;
				} catch (IOException e) {
					LOGGER.warn("Kept the copies of migrated blobs in storage location {}: {}", this.locations.name(location), e.getMessage());
					return false;
				}
			});
			if (!allowed) {
				continue;
			}
			Lock lock = this.locks.get(deletion.sha256());
			lock.lock();
			try {
				BlobEntity blob = this.index.find(deletion.sha256());
				// A blob that moved back into the location keeps its copy
				if (blob == null) {
					this.locations.backend(deletion.location()).delete(deletion.sha256());
					deleted++;
				} else if (!blob.location().equals(deletion.location())) {
					// The copy is only deleted if the recorded location really holds the content, it may be the last copy otherwise
					if (this.locations.backend(blob.location()).exists(deletion.sha256())) {
						this.locations.backend(deletion.location()).delete(deletion.sha256());
						deleted++;
					} else {
						LOGGER.warn("Blob {} is missing from storage location {}, the copy in {} is used instead", deletion.sha256(), this.locations.name(blob.location()), this.locations.name(deletion.location()));
						this.index.move(deletion.sha256(), blob.location(), deletion.location());
					}
				}
				this.index.removeDeletion(deletion.sha256(), deletion.location());
			} catch (IOException e) {
				LOGGER.warn("Failed to delete the copy of blob {} in storage location {}: {}", deletion.sha256(), this.locations.name(deletion.location()), e.getMessage());
			} finally {
				lock.unlock();
			}
		}
		return deleted;
	}

	/**
	 * Deletes temporary files (interrupted uploads, multipart caches) which were not modified for the given duration.<br>
	 *
	 * @return The number of deleted files
	 */
	public int cleanTemporaryFiles(@NonNull Duration maxAge) {
		return this.clearTemporaryFiles(maxAge).deletedFiles();
	}

	/**
	 * Deletes the temporary files which were not modified for the given duration, files marked as {@linkplain #retainTemporaryFile(Path) in use} are skipped.<br>
	 */
	public TemporaryFiles.@NonNull Cleared clearTemporaryFiles(@NonNull Duration minAge) {
		Instant threshold = Instant.now().minus(minAge);
		int deleted = 0;
		long bytes = 0;
		int skipped = 0;
		try (Stream<Path> paths = Files.list(this.tempRoot)) {
			for (Path path : (Iterable<Path>) paths::iterator) {
				try {
					BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
					if (!attributes.isRegularFile()) {
						continue;
					}
					if (!attributes.lastModifiedTime().toInstant().isBefore(threshold) || this.activeTemporaryFiles.contains(path.toAbsolutePath().normalize())) {
						skipped++;
						continue;
					}
					if (Files.deleteIfExists(path)) {
						deleted++;
						bytes += attributes.size();
					}
				} catch (IOException e) {
					LOGGER.warn("Failed to delete temporary file {}", path, e);
				}
			}
		} catch (IOException | UncheckedIOException e) {
			LOGGER.warn("Failed to clean temporary files", e);
		}
		return new TemporaryFiles.Cleared(deleted, bytes, skipped);
	}

	/**
	 * The number, size and age of the files in the temporary directory.<br>
	 */
	@NonNull
	public TemporaryFiles temporaryFiles() throws IOException {
		long files = 0;
		long bytes = 0;
		Instant oldest = null;
		try (Stream<Path> paths = Files.list(this.tempRoot)) {
			for (Path path : (Iterable<Path>) paths::iterator) {
				try {
					BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
					if (attributes.isRegularFile()) {
						files++;
						bytes += attributes.size();
						Instant modified = attributes.lastModifiedTime().toInstant();
						oldest = oldest == null || modified.isBefore(oldest) ? modified : oldest;
					}
				} catch (IOException ignored) {
					// Deleted while the directory was listed
				}
			}
		}
		return new TemporaryFiles(this.tempRoot, files, bytes, oldest, this.activeTemporaryFiles.size());
	}

	private boolean withinGracePeriod(@NonNull Instant storedAt) {
		return storedAt.isAfter(Instant.now().minus(this.orphanGracePeriod));
	}

	/**
	 * Holds the deletion of blobs until it is closed, closing it twice releases it once.<br>
	 */
	public static final class Hold implements AutoCloseable {
		
		private final Set<Hold> holds;
		private final String purpose;
		private final Instant deadline;
		
		private Hold(@NonNull Set<Hold> holds, @NonNull String purpose, @NonNull Instant deadline) {
			this.holds = holds;
			this.purpose = purpose;
			this.deadline = deadline;
		}
		
		@Override
		public void close() {
			this.holds.remove(this);
		}
	}
	
	/**
	 * Checks whether a blob is still referenced by a stored file.<br>
	 */
	@FunctionalInterface
	public interface ReferenceCheck<X extends Exception> {

		boolean isReferenced(@NonNull String sha256) throws X;
	}

	/**
	 * The result of the orphan sweep of all locations.<br>
	 *
	 * @param deleted The number of deleted orphaned blobs
	 * @param unreachable The names of the locations that could not be swept with the reason
	 */
	public record SweepResult(int deleted, @NonNull List<String> unreachable) {

		public SweepResult {
			unreachable = List.copyOf(unreachable);
		}
	}
	
	/**
	 * The result of the full sweep of one prefix directory of a location.<br>
	 *
	 * @param deleted The number of deleted orphans and stray copies
	 * @param missing The number of blobs recorded in the location that it does not hold
	 * @param parts The number of deleted leftover temporary files of uploads
	 */
	public record PrefixResult(int deleted, long missing, int parts) {}
}
