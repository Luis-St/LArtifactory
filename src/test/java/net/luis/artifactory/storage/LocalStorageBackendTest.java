package net.luis.artifactory.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class LocalStorageBackendTest {
	
	private static final String SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
	
	@TempDir
	Path root;
	
	private Path temporary(String content) throws IOException {
		return Files.writeString(Files.createTempFile(this.root, "upload-", ".tmp"), content);
	}
	
	@Test
	void storesMovesAndReadsBlobs() throws IOException {
		LocalStorageBackend backend = new LocalStorageBackend(Files.createDirectories(this.root.resolve("data")));
		Path file = this.temporary("hello");
		backend.store(file, SHA256);
		assertFalse(Files.exists(file), "the temporary file is moved");
		assertEquals(this.root.resolve("data/blobs/2c/f2/" + SHA256), backend.path(SHA256));
		assertEquals(backend.path(SHA256), backend.localFile(SHA256));
		assertTrue(backend.exists(SHA256));
		try (InputStream input = backend.open(SHA256, 1)) {
			assertEquals("ello", new String(input.readAllBytes(), StandardCharsets.UTF_8));
		}
		// Content that is stored already is kept
		backend.store(this.temporary("hello"), SHA256);
		try (Stream<StoredObject> objects = backend.list()) {
			List<StoredObject> listed = objects.toList();
			assertEquals(1, listed.size());
			assertEquals(SHA256, listed.getFirst().sha256());
			assertEquals(5, listed.getFirst().size());
		}
		assertTrue(backend.delete(SHA256));
		assertFalse(backend.delete(SHA256));
		assertFalse(backend.exists(SHA256));
		assertThrows(NoSuchFileException.class, () -> backend.open(SHA256));
	}
	
	@Test
	void uploadsAreOnlyVisibleOnceCommitted() throws IOException {
		LocalStorageBackend backend = new LocalStorageBackend(Files.createDirectories(this.root.resolve("data")));
		Path file = this.temporary("hello");
		String part = backend.upload(file, SHA256);
		assertTrue(Files.exists(file), "the temporary file stays with the caller");
		assertFalse(backend.exists(SHA256));
		try (InputStream input = backend.openPart(part)) {
			assertEquals("hello", new String(input.readAllBytes(), StandardCharsets.UTF_8));
		}
		// A corrupt copy under the final name is replaced
		Files.createDirectories(backend.path(SHA256).getParent());
		Files.writeString(backend.path(SHA256), "corrupt");
		backend.commit(part, SHA256);
		assertEquals("hello", Files.readString(backend.path(SHA256)));
		String discarded = backend.upload(this.temporary("hello"), SHA256);
		backend.discard(discarded);
		try (Stream<Path> files = Files.list(backend.path(SHA256).getParent())) {
			assertEquals(1, files.count());
		}
		assertThrows(IllegalArgumentException.class, () -> backend.openPart("../../etc/passwd"));
	}
	
	@Test
	void readsAndWritesTheMarker() throws IOException {
		LocalStorageBackend backend = new LocalStorageBackend(Files.createDirectories(this.root.resolve("data")));
		assertNull(backend.readMarker());
		assertFalse(backend.hasLayout());
		backend.writeMarker("marker-id");
		assertEquals("marker-id", backend.readMarker());
		assertEquals("marker-id", Files.readString(this.root.resolve("data/.lartifactory-location")).strip());
		backend.store(this.temporary("hello"), SHA256);
		assertTrue(backend.hasLayout());
		try (Stream<StoredObject> objects = backend.list()) {
			assertEquals(1, objects.count(), "the marker is no blob");
		}
		backend.deleteMarker();
		assertNull(backend.readMarker());
		LocalStorageBackend missing = new LocalStorageBackend(this.root.resolve("not-mounted"));
		assertThrows(StorageUnavailableException.class, () -> missing.writeMarker("marker-id"));
		assertFalse(Files.exists(this.root.resolve("not-mounted")), "the marker never creates the root");
	}
	
	@Test
	void listingSkipsPartialFiles() throws IOException {
		LocalStorageBackend backend = new LocalStorageBackend(Files.createDirectories(this.root.resolve("data")));
		Path directory = Files.createDirectories(backend.path(SHA256).getParent());
		Files.writeString(directory.resolve(StorageBackend.temporaryName(SHA256)), "partial");
		try (Stream<StoredObject> objects = backend.list()) {
			assertEquals(0, objects.count());
		}
	}
	
	@Test
	void testsAndReportsUsage() throws IOException {
		LocalStorageBackend backend = new LocalStorageBackend(Files.createDirectories(this.root.resolve("data")));
		backend.test();
		StorageUsage usage = backend.usage();
		assertNotNull(usage);
		assertTrue(usage.totalBytes() > 0);
		assertTrue(usage.freeBytes() <= usage.totalBytes());
		try (Stream<Path> files = Files.list(this.root.resolve("data/blobs"))) {
			assertEquals(0, files.count(), "the probe file is deleted");
		}
	}
	
	@Test
	void missingDirectoryIsUnavailableAndNeverCreated() throws IOException {
		LocalStorageBackend backend = new LocalStorageBackend(this.root.resolve("not-mounted"));
		assertThrows(StorageUnavailableException.class, () -> backend.exists(SHA256));
		assertThrows(StorageUnavailableException.class, () -> backend.open(SHA256));
		assertThrows(StorageUnavailableException.class, () -> backend.store(this.temporary("hello"), SHA256));
		assertThrows(StorageUnavailableException.class, backend::test);
		assertThrows(StorageUnavailableException.class, backend::list);
		assertFalse(Files.exists(this.root.resolve("not-mounted")));
	}
	
	@Test
	void rejectsInvalidDigests() {
		LocalStorageBackend backend = new LocalStorageBackend(this.root);
		assertThrows(IllegalArgumentException.class, () -> backend.path("../../etc/passwd"));
		assertThrows(IllegalArgumentException.class, () -> backend.path("A".repeat(64)));
	}
}
