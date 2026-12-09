package net.luis.artifactory.storage;

import net.luis.artifactory.config.DatabaseConfig;
import net.luis.artifactory.database.DatabaseProvider;
import net.luis.artifactory.database.entity.BlobEntity;
import net.luis.artifactory.database.entity.StorageLocationEntity;
import net.luis.artifactory.database.entity.StorageMigrationEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.settings.SettingsService;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.audit.SqlAuditUserProvider;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Objects;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the marker files of storage locations and the passes of a migration against a PostgreSQL container, skipped if docker is not available.<br>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class StorageLocationIntegrationTest {

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path directory;
	private DatabaseProvider provider;
	private SqlDatabase database;
	private StorageService storage;
	private BlobStore store;
	private int counter;

	private static String sha256(byte[] data) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
	}

	@BeforeAll
	void start() throws Exception {
		this.provider = new DatabaseProvider(new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), SqlAuditUserProvider.empty());
		this.provider.initialize();
		this.database = this.provider.getDatabase();
		this.storage = new StorageService(this.database, Files.createDirectories(directory.resolve("data")));
		this.storage.load();
		this.storage.checkLocalMarkers();
		this.store = new BlobStore(new DatabaseBlobIndex(this.database), this.storage, directory.resolve("tmp"), 1024 * 1024, Duration.ofHours(1));
	}

	@AfterAll
	void stop() throws Exception {
		if (this.storage != null) {
			this.storage.close();
		}
		if (this.provider != null) {
			this.provider.close();
		}
	}

	@BeforeEach
	void writeToTheDefaultLocation() throws Exception {
		this.storage.setWriteTarget(StorageService.DEFAULT_LOCATION);
	}

	private StorageLocationEntity location(String name) throws Exception {
		return this.storage.create(name, LocalLocationConfig.builder().path(Files.createDirectories(directory.resolve(name)).toString()).build(), "admin");
	}

	private byte[] content() {
		return ("content " + this.counter++ + " " + System.nanoTime()).getBytes(StandardCharsets.UTF_8);
	}

	@Test
	void newLocationsGetTheirMarker() throws Exception {
		StorageLocationEntity location = this.location("fresh");
		assertEquals(location.marker(), Files.readString(directory.resolve("fresh").resolve(StorageBackend.MARKER_FILE)).strip());
		assertEquals(StorageService.MarkerState.VERIFIED, Objects.requireNonNull(this.storage.lastMarkerCheck(location.id())).state());

		// An empty location gets its marker again, it can not have lost blobs
		Files.delete(directory.resolve("fresh").resolve(StorageBackend.MARKER_FILE));
		assertEquals(StorageService.MarkerState.VERIFIED, this.storage.checkMarker(location.id()).state());
		assertTrue(Files.exists(directory.resolve("fresh").resolve(StorageBackend.MARKER_FILE)));

		// Deleting the location removes its own marker
		this.storage.delete(location.id());
		assertFalse(Files.exists(directory.resolve("fresh").resolve(StorageBackend.MARKER_FILE)));
	}

	@Test
	void anUnmountedShareIsUnavailableInsteadOfWritingBelowTheMountPoint() throws Exception {
		StorageLocationEntity share = this.location("share");
		this.storage.setWriteTarget(share.id());
		byte[] content = this.content();
		String digest = this.store.store(content).sha256();
		assertEquals(share.id(), Objects.requireNonNull(this.store.index().find(digest)).location());

		// The share is unmounted, the mount point is an empty directory
		Path root = directory.resolve("share");
		try (Stream<Path> paths = Files.walk(root)) {
			paths.sorted(java.util.Comparator.reverseOrder()).filter(path -> !path.equals(root)).forEach(path -> path.toFile().delete());
		}
		assertEquals(StorageService.MarkerState.MISSING, this.storage.checkMarker(share.id()).state());
		assertEquals(503, assertThrows(HttpError.class, () -> this.store.open(digest)).status());
		assertEquals(503, assertThrows(HttpError.class, () -> this.store.store(this.content())).status());
		BlobStore.SweepResult sweep = this.store.sweepOrphans(_ -> false);
		assertTrue(sweep.unreachable().stream().anyMatch(entry -> entry.startsWith("share (")), sweep.unreachable().toString());
		try (Stream<Path> paths = Files.list(root)) {
			assertEquals(0, paths.count(), "nothing is written to the mount point");
		}
		assertEquals("The location holds blobs but its root has neither its marker .lartifactory-location nor the blobs directory, e.g. a share that is not mounted",
			Objects.requireNonNull(this.storage.lastMarkerCheck(share.id())).message());
		assertFalse(this.storage.test(share.id()).success());

		// Mounted again, the location works
		Path file = root.resolve("blobs/" + digest.substring(0, 2) + "/" + digest.substring(2, 4) + "/" + digest);
		Files.createDirectories(file.getParent());
		Files.write(file, content);
		Files.writeString(root.resolve(StorageBackend.MARKER_FILE), share.marker());
		assertEquals(StorageService.MarkerState.VERIFIED, this.storage.checkMarker(share.id()).state());
		assertArrayEquals(content, this.store.read(digest));
		assertThrows(IllegalStateException.class, () -> this.storage.update(share.id(), null, LocalLocationConfig.builder().path(directory.resolve("elsewhere").toString()).build(), null),
			"a location that holds blobs can not move");
	}

	@Test
	void twoLocationsReachingTheSamePlaceAreRefused() throws Exception {
		StorageLocationEntity first = this.location("first");
		// A second path to the same place, e.g. a bind mount, carries the marker of the first location
		Path alias = Files.createDirectories(directory.resolve("alias"));
		Files.copy(directory.resolve("first").resolve(StorageBackend.MARKER_FILE), alias.resolve(StorageBackend.MARKER_FILE));
		IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
			() -> this.storage.create("alias", LocalLocationConfig.builder().path(alias.toString()).build(), "admin"));
		assertTrue(refused.getMessage().contains("first"), refused.getMessage());

		// A location whose root later holds the marker of another one is neither activated nor swept
		StorageLocationEntity other = this.location("other");
		Files.copy(directory.resolve("first").resolve(StorageBackend.MARKER_FILE), directory.resolve("other").resolve(StorageBackend.MARKER_FILE), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
		assertEquals(StorageService.MarkerState.FOREIGN, this.storage.checkMarker(other.id()).state());
		assertThrows(IllegalArgumentException.class, () -> this.storage.setWriteTarget(other.id()));
		SettingsService settings = new SettingsService(this.database);
		settings.load();
		try (StorageMigrationService migrations = new StorageMigrationService(this.database, this.storage, this.store, settings, Duration.ofHours(1))) {
			assertThrows(IllegalArgumentException.class, () -> migrations.start(MigrationRequest.builder().source(first.id()).target(other.id()).build(), "admin"));
		}
		BlobStore.SweepResult sweep = this.store.sweepOrphans(_ -> false);
		assertTrue(sweep.unreachable().stream().anyMatch(entry -> entry.startsWith("other (") && entry.contains("first")), sweep.unreachable().toString());

		// Deleting it keeps the marker that belongs to the first location
		this.storage.delete(other.id());
		assertEquals(first.marker(), Files.readString(directory.resolve("other").resolve(StorageBackend.MARKER_FILE)).strip());
		this.storage.delete(first.id());
	}

	@Test
	void blobsRecordedInTheSourceDuringTheMigrationAreMovedByAFurtherPass() throws Exception {
		StorageLocationEntity source = this.location("pass-source");
		StorageLocationEntity target = this.location("pass-target");
		this.storage.setWriteTarget(source.id());
		for (int i = 0; i < 3; i++) {
			this.store.store(this.content());
		}
		SettingsService settings = new SettingsService(this.database);
		settings.load();
		try (StorageMigrationService migrations = new StorageMigrationService(this.database, this.storage, this.store, settings, Duration.ofHours(1))) {
			// Slow enough that the blob below is recorded after the cursor passed its digest
			settings.set(StorageMigrationService.PARALLELISM, 1L, "admin");
			settings.set(StorageMigrationService.MAX_BYTES_PER_SECOND, 40L, "admin");
			StorageMigrationEntity migration = migrations.start(MigrationRequest.builder().source(source.id()).target(target.id()).verify(false).build(), "admin");
			Thread.sleep(300);
			byte[] late = "late".getBytes(StandardCharsets.UTF_8);
			String digest = sha256(late);
			LocalStorageBackend backend = new LocalStorageBackend(directory.resolve("pass-source"));
			Path file = backend.path(digest);
			Files.createDirectories(file.getParent());
			Files.write(file, late);
			this.store.index().put(new BlobEntity(digest, source.id(), late.length, Instant.now()));

			long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
			StorageMigrationEntity current = Objects.requireNonNull(migrations.get(migration.id()));
			while (!StorageMigrationService.COMPLETED.equals(current.state()) && !StorageMigrationService.FAILED.equals(current.state()) && System.nanoTime() < deadline) {
				Thread.sleep(50);
				current = Objects.requireNonNull(migrations.get(migration.id()));
			}
			assertEquals(StorageMigrationService.COMPLETED, current.state(), current.lastError());
			assertEquals(4, current.movedBlobs());
			assertEquals(0, this.storage.blobUsage(source.id()).blobs(), "completed only once the source holds no blob");
			assertEquals(target.id(), Objects.requireNonNull(this.store.index().find(digest)).location());
		} finally {
			settings.set(StorageMigrationService.MAX_BYTES_PER_SECOND, null, "admin");
		}
	}
}
