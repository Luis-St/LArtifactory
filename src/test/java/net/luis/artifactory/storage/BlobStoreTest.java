package net.luis.artifactory.storage;

import net.luis.artifactory.database.entity.BlobEntity;
import net.luis.artifactory.http.HttpError;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class BlobStoreTest {

	private static final byte[] HELLO = "hello".getBytes(StandardCharsets.UTF_8);
	private static final String HELLO_SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";

	@TempDir
	Path root;
	private MemoryBlobIndex index;
	private FixedLocations locations;
	private LocalStorageBackend local;

	@BeforeEach
	void setUp() throws IOException {
		this.index = new MemoryBlobIndex();
		this.local = new LocalStorageBackend(Files.createDirectories(this.root.resolve("data")));
		this.locations = new FixedLocations("default", this.local);
	}

	private BlobStore store(long maxSize, Duration grace) {
		return new BlobStore(this.index, this.locations, this.root.resolve("tmp"), maxSize, grace);
	}

	private void age(String sha256, Duration age) {
		BlobEntity blob = this.index.find(sha256);
		this.index.put(new BlobEntity(sha256, blob.location(), blob.size(), Instant.now().minus(age)));
	}

	@Test
	void storesContentAddressedWithDigestsInTheExistingLayout() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		StoredBlob blob = store.store(HELLO);
		assertEquals(HELLO_SHA256, blob.sha256());
		assertEquals("aaf4c61ddcc5e8a2dabede0f3b482cd9aea9434d", blob.sha1());
		assertEquals(5, blob.size());
		assertArrayEquals(HELLO, store.read(blob.sha256()));
		assertTrue(Files.exists(this.root.resolve("data/blobs/2c/f2").resolve(blob.sha256())), "the layout of existing installations must not change");
		assertEquals("default", this.index.find(blob.sha256()).location());
		assertEquals(5, this.index.find(blob.sha256()).size());
	}

	@Test
	void opensFromAnOffset() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		store.store(HELLO);
		try (InputStream input = store.open(HELLO_SHA256, 2)) {
			assertEquals("llo", new String(input.readAllBytes(), StandardCharsets.UTF_8));
		}
	}

	@Test
	void rejectsContentLargerThanMaxSize() {
		BlobStore store = this.store(4, Duration.ZERO);
		HttpError error = assertThrows(HttpError.class, () -> store.store(HELLO));
		assertEquals(413, error.status());
		assertEquals(0, store.cleanTemporaryFiles(Duration.ZERO), "the temporary upload file must be removed");
		assertTrue(this.index.blobs.isEmpty());
	}

	@Test
	void writesNewBlobsToTheWriteTarget() throws IOException {
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second")));
		this.locations.backends.put("second", second);
		this.locations.writeTarget = "second";
		BlobStore store = this.store(1024, Duration.ZERO);
		store.store(HELLO);
		assertEquals("second", this.index.find(HELLO_SHA256).location());
		assertTrue(second.exists(HELLO_SHA256));
		assertFalse(this.local.exists(HELLO_SHA256));
	}

	@Test
	void storesMissingContentAgain() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		store.store(HELLO);
		Files.delete(this.local.path(HELLO_SHA256));
		store.store(HELLO);
		assertTrue(store.exists(HELLO_SHA256));
	}

	@Test
	void keepsReferencedBlobs() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		StoredBlob blob = store.store(HELLO);
		assertFalse(store.deleteIfUnreferenced(blob.sha256(), _ -> true));
		assertTrue(store.exists(blob.sha256()));
	}

	@Test
	void deletesUnreferencedBlobsAfterTheGracePeriod() throws IOException {
		BlobStore store = this.store(1024, Duration.ofHours(1));
		StoredBlob blob = store.store(HELLO);
		assertFalse(store.deleteIfUnreferenced(blob.sha256(), _ -> false), "within the grace period");
		this.age(blob.sha256(), Duration.ofHours(2));
		assertTrue(store.deleteIfUnreferenced(blob.sha256(), _ -> false));
		assertFalse(store.exists(blob.sha256()));
		assertNull(this.index.find(blob.sha256()));
	}

	@Test
	void storingExistingContentRestartsGracePeriod() throws IOException {
		BlobStore store = this.store(1024, Duration.ofHours(1));
		StoredBlob blob = store.store(HELLO);
		this.age(blob.sha256(), Duration.ofHours(2));
		store.store(HELLO);
		assertFalse(store.deleteIfUnreferenced(blob.sha256(), _ -> false), "a concurrent upload of the same content must keep the blob");
	}

	private static BlobStore.ReferenceCheck<RuntimeException> referencedBy(MemoryBlobIndex index) {
		return index.referenced::contains;
	}

	@Test
	void orphanSweepFindsUnreferencedBlobsInTheIndexWithoutListing() throws IOException {
		LocalStorageBackend unlisted = new LocalStorageBackend(this.root.resolve("data")) {
			@Override
			public PrefixListing list(String prefix) {
				throw new AssertionError("the orphan sweep must not list the location");
			}
		};
		this.locations.backends.put("default", unlisted);
		BlobStore store = this.store(1024, Duration.ofHours(1));
		StoredBlob orphan = store.store("orphan".getBytes(StandardCharsets.UTF_8));
		StoredBlob referenced = store.store("referenced".getBytes(StandardCharsets.UTF_8));
		StoredBlob young = store.store("young".getBytes(StandardCharsets.UTF_8));
		this.age(orphan.sha256(), Duration.ofHours(2));
		this.age(referenced.sha256(), Duration.ofHours(2));
		this.index.referenced.add(referenced.sha256());
		BlobStore.SweepResult result = store.sweepOrphans(referencedBy(this.index));
		assertEquals(1, result.deleted());
		assertTrue(result.unreachable().isEmpty());
		assertFalse(Files.exists(this.local.path(orphan.sha256())));
		assertNull(this.index.find(orphan.sha256()));
		assertTrue(store.exists(referenced.sha256()));
		assertTrue(store.exists(young.sha256()), "a blob within the grace period may belong to an upload that is not committed yet");
	}

	@Test
	void orphanSweepChecksTheReferenceAgainUnderTheLock() throws IOException {
		BlobStore store = this.store(1024, Duration.ofHours(1));
		StoredBlob blob = store.store(HELLO);
		this.age(blob.sha256(), Duration.ofHours(2));
		// The index query found it unreferenced, a file committed since then references it
		assertEquals(0, store.sweepOrphans(_ -> true).deleted());
		assertTrue(store.exists(blob.sha256()));
	}

	@Test
	void fullSweepDeletesContentWithoutARecord() throws IOException {
		BlobStore store = this.store(1024, Duration.ofHours(1));
		// A file stored before the blob index existed and never referenced
		String legacy = "a".repeat(64);
		Path legacyFile = Files.createDirectories(this.local.path(legacy).getParent()).resolve(legacy);
		Files.writeString(legacyFile, "legacy");
		Files.setLastModifiedTime(legacyFile, FileTime.from(Instant.now().minus(Duration.ofHours(2))));
		assertEquals(0, store.sweepOrphans(_ -> false).deleted(), "the orphan sweep only knows the recorded blobs");
		assertTrue(Files.exists(legacyFile));
		assertEquals(new BlobStore.PrefixResult(0, 0, 0), store.sweepPrefix("default", "ab", _ -> false, BlobStore.PART_MIN_AGE), "only the listed prefix is swept");
		assertEquals(new BlobStore.PrefixResult(1, 0, 0), store.sweepPrefix("default", "aa", _ -> false, BlobStore.PART_MIN_AGE));
		assertFalse(Files.exists(legacyFile));
	}

	@Test
	void fullSweepRestoresTheRecordOfReferencedContent() throws IOException {
		BlobStore store = this.store(1024, Duration.ofHours(1));
		store.store(HELLO);
		this.index.remove(HELLO_SHA256);
		Files.setLastModifiedTime(this.local.path(HELLO_SHA256), FileTime.from(Instant.now().minus(Duration.ofHours(2))));
		assertEquals(0, store.sweepPrefix("default", "2c", _ -> true, BlobStore.PART_MIN_AGE).deleted());
		assertEquals("default", this.index.find(HELLO_SHA256).location());
	}

	@Test
	void fullSweepReportsMissingBlobsAndFailsForUnreachableLocations() throws IOException {
		this.locations.backends.put("offline", new LocalStorageBackend(this.root.resolve("not-mounted")));
		BlobStore store = this.store(1024, Duration.ofHours(1));
		store.store(HELLO);
		StoredBlob young = store.store("young".getBytes(StandardCharsets.UTF_8));
		this.age(HELLO_SHA256, Duration.ofHours(2));
		Files.delete(this.local.path(HELLO_SHA256));
		assertEquals(1, store.sweepPrefix("default", "2c", _ -> true, BlobStore.PART_MIN_AGE).missing());
		Files.delete(this.local.path(young.sha256()));
		assertEquals(0, store.sweepPrefix("default", young.sha256().substring(0, 2), _ -> true, BlobStore.PART_MIN_AGE).missing(), "a blob stored within the grace period is not reported");
		assertThrows(StorageUnavailableException.class, () -> store.sweepPrefix("offline", "2c", _ -> true, BlobStore.PART_MIN_AGE));

		BlobStore.SweepResult result = store.sweepOrphans(_ -> true);
		assertEquals(1, result.unreachable().size());
		assertTrue(result.unreachable().getFirst().startsWith("offline (The storage directory "), result.unreachable().toString());
	}

	@Test
	void fullSweepDeletesStrayCopiesOnlyIfTheRecordedLocationHoldsTheContent() throws IOException {
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second")));
		this.locations.backends.put("second", second);
		BlobStore store = this.store(1024, Duration.ofHours(1));
		store.store(HELLO);
		// A stray copy in the second location, e.g. left by an interrupted migration
		Path stray = Files.createDirectories(second.path(HELLO_SHA256).getParent()).resolve(HELLO_SHA256);
		Files.write(stray, HELLO);
		Files.setLastModifiedTime(stray, FileTime.from(Instant.now().minus(Duration.ofHours(2))));
		assertEquals(1, store.sweepPrefix("second", "2c", _ -> true, BlobStore.PART_MIN_AGE).deleted());
		assertFalse(Files.exists(stray));

		// The recorded location lost the content, the stray copy is used instead
		Files.write(stray, HELLO);
		Files.setLastModifiedTime(stray, FileTime.from(Instant.now().minus(Duration.ofHours(2))));
		Files.delete(this.local.path(HELLO_SHA256));
		assertEquals(0, store.sweepPrefix("second", "2c", _ -> true, BlobStore.PART_MIN_AGE).deleted());
		assertEquals("second", this.index.find(HELLO_SHA256).location());
		assertArrayEquals(HELLO, store.read(HELLO_SHA256));
	}

	@Test
	void fullSweepDeletesOnlyOldLeftoverTemporaryFiles() throws IOException {
		BlobStore store = this.store(1024, Duration.ofHours(1));
		Path directory = Files.createDirectories(this.local.path(HELLO_SHA256).getParent());
		Path old = Files.writeString(directory.resolve(StorageBackend.temporaryName(HELLO_SHA256)), "crashed upload");
		Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(Duration.ofDays(2))));
		Path recent = Files.writeString(directory.resolve(StorageBackend.temporaryName(HELLO_SHA256)), "upload in progress");
		Path unrelated = Files.writeString(directory.resolve(".probe-1"), "not a temporary file of an upload");
		Files.setLastModifiedTime(unrelated, FileTime.from(Instant.now().minus(Duration.ofDays(2))));
		assertEquals(new BlobStore.PrefixResult(0, 0, 1), store.sweepPrefix("default", "2c", _ -> false, BlobStore.PART_MIN_AGE));
		assertFalse(Files.exists(old));
		assertTrue(Files.exists(recent), "a temporary file younger than the minimum age may belong to an upload in progress");
		assertTrue(Files.exists(unrelated), "only the temporary files of uploads are deleted");
	}

	@Test
	void fullSweepKeepsTheTemporaryFileOfARunningMigration() throws Exception {
		BlobStore[] store = new BlobStore[1];
		BlobStore.PrefixResult[] during = new BlobStore.PrefixResult[1];
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second"))) {
			@Override
			public String upload(Path file, String sha256) throws IOException {
				String part = super.upload(file, sha256);
				// Even without a minimum age the copy of the running migration is kept
				during[0] = store[0].sweepPrefix("second", "2c", _ -> true, Duration.ZERO);
				return part;
			}
		};
		this.locations.backends.put("second", second);
		store[0] = this.store(1024, Duration.ofHours(1));
		store[0].store(HELLO);
		assertEquals(5, store[0].move(HELLO_SHA256, "default", "second", true, Duration.ofHours(1), null));
		assertEquals(0, during[0].parts());
		assertArrayEquals(HELLO, Files.readAllBytes(second.path(HELLO_SHA256)), "the migration committed its copy");
	}

	@Test
	void movesBlobsAndDeletesTheSourceCopyOnceDue() throws Exception {
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second")));
		this.locations.backends.put("second", second);
		BlobStore store = this.store(1024, Duration.ofHours(1));
		store.store(HELLO);
		assertEquals(5, store.move(HELLO_SHA256, "default", "second", true, Duration.ofHours(1), null));
		assertEquals("second", this.index.find(HELLO_SHA256).location());
		assertTrue(second.exists(HELLO_SHA256));
		assertTrue(this.local.exists(HELLO_SHA256), "a reader may have opened the source copy just before");
		assertTrue(this.index.deletionPending(HELLO_SHA256, "default"));
		assertEquals(0, store.processDeletions(), "the deletion is not due yet");
		assertEquals(0, store.sweepPrefix("default", "2c", _ -> true, Duration.ZERO).deleted(), "the full sweep leaves a copy with a pending deletion alone");

		this.index.scheduleDeletion(HELLO_SHA256, "default", Instant.now().minusSeconds(1));
		assertEquals(1, store.processDeletions());
		assertFalse(this.local.exists(HELLO_SHA256));
		assertFalse(this.index.deletionPending(HELLO_SHA256, "default"));
		assertArrayEquals(HELLO, store.read(HELLO_SHA256));
		assertEquals(-1, store.move(HELLO_SHA256, "default", "second", true, Duration.ZERO, null), "the blob is not in the source any more");
	}

	@Test
	void keepsTheSourceCopyIfTheTargetLostTheContent() throws Exception {
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second")));
		this.locations.backends.put("second", second);
		BlobStore store = this.store(1024, Duration.ofHours(1));
		store.store(HELLO);
		store.move(HELLO_SHA256, "default", "second", true, Duration.ofHours(1), null);
		Files.delete(second.path(HELLO_SHA256));
		this.index.scheduleDeletion(HELLO_SHA256, "default", Instant.now().minusSeconds(1));
		assertEquals(0, store.processDeletions(), "the source copy is the last copy");
		assertTrue(this.local.exists(HELLO_SHA256));
		assertEquals("default", this.index.find(HELLO_SHA256).location());
		assertFalse(this.index.deletionPending(HELLO_SHA256, "default"));
		assertArrayEquals(HELLO, store.read(HELLO_SHA256));
	}

	@Test
	void movingABlobDoesNotHoldItsLockWhileCopying() throws Exception {
		BlobStore[] store = new BlobStore[1];
		boolean[] storedDuringCopy = new boolean[1];
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second"))) {
			@Override
			public String upload(Path file, String sha256) throws IOException {
				String part = super.upload(file, sha256);
				// An upload of the same content takes the lock of the blob, it would wait forever if the copy held it
				Thread thread = Thread.ofPlatform().start(() -> {
					try {
						store[0].store(HELLO);
						storedDuringCopy[0] = true;
					} catch (IOException e) {
						throw new java.io.UncheckedIOException(e);
					}
				});
				try {
					thread.join(Duration.ofSeconds(5));
				} catch (InterruptedException e) {
					throw new IOException(e);
				}
				return part;
			}
		};
		this.locations.backends.put("second", second);
		store[0] = this.store(1024, Duration.ofHours(1));
		store[0].store(HELLO);
		assertEquals(5, store[0].move(HELLO_SHA256, "default", "second", true, Duration.ofHours(1), null));
		assertTrue(storedDuringCopy[0], "the upload of the same content finished while the blob was copied");
		assertEquals("second", this.index.find(HELLO_SHA256).location());
	}
	
	@Test
	void moveDiscardsTheCopyIfTheBlobWasDeletedMeanwhile() throws Exception {
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second"))) {
			@Override
			public String upload(Path file, String sha256) throws IOException {
				String part = super.upload(file, sha256);
				// Deleted while it is copied
				BlobStoreTest.this.index.remove(sha256);
				return part;
			}
		};
		this.locations.backends.put("second", second);
		BlobStore store = this.store(1024, Duration.ofHours(1));
		store.store(HELLO);
		assertEquals(-1, store.move(HELLO_SHA256, "default", "second", true, Duration.ofHours(1), null));
		assertFalse(second.exists(HELLO_SHA256));
		try (java.util.stream.Stream<Path> files = Files.walk(this.root.resolve("second"))) {
			assertTrue(files.noneMatch(path -> path.getFileName().toString().endsWith(".part")), "the copy is discarded");
		}
	}
	
	@Test
	void keepsContentOfLocationsThatMayNotDelete() throws IOException {
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second")));
		this.locations.backends.put("second", second);
		BlobStore store = this.store(1024, Duration.ofHours(1));
		store.store(HELLO);
		assertEquals(5, store.move(HELLO_SHA256, "default", "second", false, Duration.ofHours(1), null));
		this.index.scheduleDeletion(HELLO_SHA256, "default", Instant.now().minusSeconds(1));
		this.locations.undeletable.add("default");
		assertEquals(0, store.processDeletions(), "a location without its own marker keeps its copies");
		assertTrue(this.local.exists(HELLO_SHA256));
		assertTrue(this.index.deletionPending(HELLO_SHA256, "default"), "the deletion is retried once the marker is back");
		BlobStore.SweepResult result = store.sweepOrphans(_ -> false);
		assertEquals(1, result.unreachable().size());
		assertTrue(result.unreachable().getFirst().startsWith("default ("), result.unreachable().toString());
		this.locations.undeletable.clear();
		assertEquals(1, store.processDeletions());
		assertFalse(this.local.exists(HELLO_SHA256));
	}
	
	@Test
	void moveFailsAndKeepsTheBlobIfTheSourceContentIsCorrupt() throws IOException {
		LocalStorageBackend second = new LocalStorageBackend(Files.createDirectories(this.root.resolve("second")));
		this.locations.backends.put("second", second);
		BlobStore store = this.store(1024, Duration.ofHours(1));
		store.store(HELLO);
		Files.writeString(this.local.path(HELLO_SHA256), "corrupt");
		assertThrows(IOException.class, () -> store.move(HELLO_SHA256, "default", "second", true, Duration.ZERO, null));
		assertEquals("default", this.index.find(HELLO_SHA256).location());
		assertFalse(second.exists(HELLO_SHA256));
	}

	@Test
	void providesLocalFilesOfLocalAndRemoteBlobs() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		store.store(HELLO);
		assertEquals(this.local.path(HELLO_SHA256), store.withLocalFile(HELLO_SHA256, path -> path), "a local blob is passed as its file");

		// A backend without local files is downloaded into the temporary directory and the download is deleted afterwards
		StorageBackend remote = new LocalStorageBackend(this.root.resolve("data")) {
			@Override
			public Path localFile(String sha256) {
				return null;
			}
		};
		this.locations.backends.put("default", remote);
		Path[] seen = new Path[1];
		String content = store.withLocalFile(HELLO_SHA256, path -> {
			seen[0] = path;
			return Files.readString(path);
		});
		assertEquals("hello", content);
		assertTrue(seen[0].startsWith(this.root.resolve("tmp")));
		assertFalse(Files.exists(seen[0]));
		assertThrows(NoSuchFileException.class, () -> store.withLocalFile("b".repeat(64), path -> path));
	}

	@Test
	void answersServiceUnavailableForBlobsOfUnreachableLocations() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		this.index.put(new BlobEntity(HELLO_SHA256, "offline", 5, Instant.now()));
		this.locations.backends.put("offline", new LocalStorageBackend(this.root.resolve("not-mounted")));
		assertEquals(503, assertThrows(HttpError.class, () -> store.open(HELLO_SHA256)).status());
		assertEquals(503, assertThrows(HttpError.class, () -> store.withLocalFile(HELLO_SHA256, path -> path)).status());
		assertEquals(503, assertThrows(HttpError.class, () -> store.exists(HELLO_SHA256)).status());
	}

	@Test
	void cleansOnlyOldTemporaryFiles() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		Path old = Files.writeString(this.root.resolve("tmp/old.tmp"), "old");
		Path recent = Files.writeString(this.root.resolve("tmp/recent.tmp"), "recent");
		Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(Duration.ofDays(2))));
		assertEquals(1, store.cleanTemporaryFiles(Duration.ofDays(1)));
		assertFalse(Files.exists(old));
		assertTrue(Files.exists(recent));
	}

	@Test
	void clearingTemporaryFilesSkipsYoungAndRetainedFiles() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		Path old = Files.writeString(this.root.resolve("tmp/old.tmp"), "old");
		Path upload = Files.writeString(this.root.resolve("tmp/oci-upload.tmp"), "open upload");
		Path recent = Files.writeString(this.root.resolve("tmp/recent.tmp"), "recent");
		for (Path path : new Path[] { old, upload }) {
			Files.setLastModifiedTime(path, FileTime.from(Instant.now().minus(Duration.ofHours(3))));
		}
		store.retainTemporaryFile(upload);

		TemporaryFiles before = store.temporaryFiles();
		assertEquals(3, before.files());
		assertEquals(3 + 11 + 6, before.bytes());
		assertEquals(1, before.retained());
		assertTrue(before.oldest().isBefore(Instant.now().minus(Duration.ofHours(2))));

		TemporaryFiles.Cleared cleared = store.clearTemporaryFiles(Duration.ofHours(1));
		assertEquals(1, cleared.deletedFiles());
		assertEquals(3, cleared.deletedBytes());
		assertEquals(2, cleared.skippedFiles());
		assertFalse(Files.exists(old));
		assertTrue(Files.exists(upload));
		assertTrue(Files.exists(recent));

		store.releaseTemporaryFile(upload);
		assertEquals(1, store.clearTemporaryFiles(Duration.ofHours(1)).deletedFiles());
		assertFalse(Files.exists(upload));
	}

	@Test
	void rejectsInvalidDigests() {
		BlobStore store = this.store(1024, Duration.ZERO);
		assertThrows(IllegalArgumentException.class, () -> store.open("../../etc/passwd"));
		assertThrows(IllegalArgumentException.class, () -> store.exists("A".repeat(64)));
	}
	
	@Test
	void holdKeepsUnreferencedBlobsUntilItIsClosed() throws IOException {
		BlobStore store = this.store(1024, Duration.ZERO);
		StoredBlob blob = store.store("held".getBytes(StandardCharsets.UTF_8));
		BlobStore.Hold hold = store.hold();
		assertFalse(store.deleteIfUnreferenced(blob.sha256(), _ -> false), "no blob is deleted while a hold is open");
		assertEquals(0, store.sweepOrphans(_ -> false).deleted());
		hold.close();
		// Closing twice releases the hold once, a second hold stays in place
		BlobStore.Hold second = store.hold();
		hold.close();
		assertFalse(store.deleteIfUnreferenced(blob.sha256(), _ -> false));
		second.close();
		assertTrue(store.deleteIfUnreferenced(blob.sha256(), _ -> false));
	}
	
	@Test
	void holdEndsAtItsDeadline() throws IOException {
		BlobStore store = new BlobStore(this.root, 1024, Duration.ZERO);
		StoredBlob blob = store.store("hung".getBytes(StandardCharsets.UTF_8));
		// A hold that is never closed, e.g. of a hung export, no longer blocks the deletion once its deadline passed
		BlobStore.Hold hung = store.hold("hung export", Duration.ofMillis(-1));
		assertTrue(store.deleteIfUnreferenced(blob.sha256(), _ -> false));
		hung.close();
	}
	
	@Test
	void restoreVerifiedReplacesAStoredBlobWithMatchingContent() throws IOException {
		BlobStore store = new BlobStore(this.root, 4, Duration.ZERO);
		StoredBlob blob = store.storeVerified(new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)), "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824");
		assertNotNull(blob);
		java.nio.file.Files.writeString(store.path(blob.sha256()), "damaged");
		assertNull(store.restoreVerified(new ByteArrayInputStream("other".getBytes(StandardCharsets.UTF_8)), blob.sha256()));
		assertEquals("damaged", java.nio.file.Files.readString(store.path(blob.sha256())), "content with another digest does not replace the stored blob");
		assertNotNull(store.restoreVerified(new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)), blob.sha256()));
		assertEquals("hello", java.nio.file.Files.readString(store.path(blob.sha256())));
	}
	
	@Test
	void storeVerifiedDiscardsContentWithAnotherDigest() throws IOException {
		BlobStore store = this.store(4, Duration.ZERO);
		String sha256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
		assertNull(store.storeVerified(new ByteArrayInputStream("other".getBytes(StandardCharsets.UTF_8)), sha256));
		assertFalse(store.exists(sha256));
		// The maximum upload size does not apply to the content of an archive
		StoredBlob blob = store.storeVerified(new ByteArrayInputStream("hello".getBytes(StandardCharsets.UTF_8)), sha256);
		assertNotNull(blob);
		assertEquals(5, blob.size());
		assertEquals(0, store.cleanTemporaryFiles(Duration.ZERO), "the temporary files must be removed");
	}
}
