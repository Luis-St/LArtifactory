package net.luis.artifactory.storage;

import net.luis.artifactory.config.DatabaseConfig;
import net.luis.artifactory.database.DatabaseProvider;
import net.luis.artifactory.database.Tables;
import net.luis.artifactory.database.entity.BlobEntity;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.StorageLocationEntity;
import net.luis.artifactory.database.entity.StorageMigrationEntity;
import net.luis.artifactory.settings.SettingsService;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.audit.SqlAuditUserProvider;
import net.luis.utils.io.database.table.SqlTable;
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
import java.util.*;

import static net.luis.artifactory.database.Tables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the schema migration of the blob index and storage migrations against a PostgreSQL container, skipped if docker is not available.<br>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class StorageMigrationIntegrationTest {

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path directory;
	private DatabaseProvider provider;
	private SqlDatabase database;
	private Path storagePath;
	private List<String> existing;

	private static String sha256(byte[] data) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
	}

	@BeforeAll
	void start() throws Exception {
		this.provider = new DatabaseProvider(new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), SqlAuditUserProvider.empty());
		this.database = this.provider.getDatabase();
		this.storagePath = Files.createDirectories(directory.resolve("data"));
		// An installation from before storage locations: files in the baseline tables and their blobs below the storage path
		for (SqlTable<?> table : Tables.BASELINE) {
			this.database.table(table).createIfNotExists();
		}
		this.existing = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			byte[] content = ("existing content " + i).getBytes(StandardCharsets.UTF_8);
			String digest = sha256(content);
			this.existing.add(digest);
			Path file = this.storagePath.resolve("blobs/" + digest.substring(0, 2) + "/" + digest.substring(2, 4) + "/" + digest);
			Files.createDirectories(file.getParent());
			Files.write(file, content);
			for (String repository : List.of("first", "second")) {
				this.database.from(FILES).insert(new FileEntity(repository, "file-" + i, null, null, content.length, digest, "sha1", "md5", "sha512", "text/plain", null, Instant.now(), null)).execute();
			}
		}
		this.provider.initialize();
	}

	@AfterAll
	void stop() throws Exception {
		if (this.provider != null) {
			this.provider.close();
		}
	}

	private BlobStore blobStore(StorageService storage) {
		return new BlobStore(new DatabaseBlobIndex(this.database), storage, directory.resolve("tmp"), 1024 * 1024, Duration.ofHours(1));
	}

	private StorageMigrationEntity await(StorageMigrationService migrations, String id, String state) throws Exception {
		long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
		StorageMigrationEntity migration = migrations.get(id);
		while (!state.equals(Objects.requireNonNull(migration).state()) && System.nanoTime() < deadline) {
			Thread.sleep(50);
			migration = migrations.get(id);
		}
		assertEquals(state, migration.state(), "state of migration " + id + ", error: " + migration.lastError());
		return migration;
	}

	private void reset() throws Exception {
		this.database.from(STORAGE_MIGRATIONS).delete().allowAll().execute();
		this.database.from(BLOB_DELETIONS).delete().allowAll().execute();
	}

	@Test
	@Order(1)
	void schemaMigrationRecordsExistingBlobsInTheDefaultLocation() throws Exception {
		List<StorageLocationEntity> locations = this.database.from(STORAGE_LOCATIONS).select().fetch();
		assertEquals(1, locations.size());
		StorageLocationEntity location = locations.getFirst();
		assertEquals(StorageService.DEFAULT_LOCATION, location.id());
		assertEquals("local", location.type());
		assertEquals("{}", location.config(), "the default location follows ARTIFACTORY_STORAGE_PATH");
		assertTrue(location.writeTarget());
		List<BlobEntity> blobs = this.database.from(BLOBS).select().fetch();
		assertEquals(new HashSet<>(this.existing), new HashSet<>(blobs.stream().map(BlobEntity::sha256).toList()), "one row per distinct digest of the files");
		assertTrue(blobs.stream().allMatch(blob -> StorageService.DEFAULT_LOCATION.equals(blob.location()) && blob.size() > 0));

		// The existing files are read where they are, nothing was moved, and the default location gets its marker on the first start
		StorageService storage = new StorageService(this.database, this.storagePath);
		storage.load();
		assertFalse(Files.exists(this.storagePath.resolve(StorageBackend.MARKER_FILE)));
		storage.checkLocalMarkers();
		assertEquals(Objects.requireNonNull(storage.get(StorageService.DEFAULT_LOCATION)).marker(), Files.readString(this.storagePath.resolve(StorageBackend.MARKER_FILE)).strip());
		BlobStore store = this.blobStore(storage);
		for (String digest : this.existing) {
			assertEquals(digest, sha256(store.read(digest)));
		}
	}

	@Test
	@Order(2)
	void migratesBlobsVerifiesThemSwitchesTheLocationAndDeletesTheSourceLater() throws Exception {
		this.reset();
		StorageService storage = new StorageService(this.database, this.storagePath);
		storage.load();
		BlobStore store = this.blobStore(storage);
		SettingsService settings = new SettingsService(this.database);
		settings.load();
		StorageMigrationService migrations = new StorageMigrationService(this.database, storage, store, settings, Duration.ofHours(1));
		try {
			StoredBlob fresh = store.store("fresh content".getBytes(StandardCharsets.UTF_8));
			StorageLocationEntity target = storage.create("second", LocalLocationConfig.builder().path(Files.createDirectories(directory.resolve("second")).toString()).build(), "admin");
			assertThrows(IllegalArgumentException.class, () -> storage.create("same-place", LocalLocationConfig.builder().path(directory.resolve("second").toString()).build(), "admin"));

			StorageMigrationEntity started = migrations.start(MigrationRequest.builder().source(StorageService.DEFAULT_LOCATION).target(target.id()).build(), "admin");
			assertEquals(4, started.totalBlobs());
			assertEquals(target.id(), storage.writeTarget(), "the source was the write target, the target takes over");
			assertThrows(IllegalArgumentException.class, () -> migrations.start(MigrationRequest.builder().source(target.id()).target(StorageService.DEFAULT_LOCATION).build(), "admin"),
				"only one migration at a time per location");
			StorageMigrationEntity completed = this.await(migrations, started.id(), StorageMigrationService.COMPLETED);
			assertEquals(4, completed.movedBlobs());
			assertEquals(0, completed.failedBlobs());
			assertNotNull(completed.finishedAt());
			assertEquals(StorageService.ACTIVE, Objects.requireNonNull(storage.get(StorageService.DEFAULT_LOCATION)).state(), "the source gets its state back");

			assertEquals(0, storage.blobUsage(StorageService.DEFAULT_LOCATION).blobs());
			assertEquals(4, storage.blobUsage(target.id()).blobs());
			LocalStorageBackend source = (LocalStorageBackend) storage.backend(StorageService.DEFAULT_LOCATION);
			LocalStorageBackend copy = (LocalStorageBackend) storage.backend(target.id());
			for (String digest : this.existing) {
				assertTrue(Files.exists(copy.path(digest)));
				assertTrue(Files.exists(source.path(digest)), "the source copy is kept until its deletion is due");
				assertEquals(digest, sha256(store.read(digest)));
			}
			assertTrue(Files.exists(copy.path(fresh.sha256())));
			assertEquals(4, this.database.from(BLOB_DELETIONS).select().count());
			assertThrows(IllegalArgumentException.class, () -> storage.delete(StorageService.DEFAULT_LOCATION), "the source still holds copies waiting for their deletion");

			// The deletions become due
			this.database.from(BLOB_DELETIONS).update().set(BLOB_DELETION_DUE_AT, Instant.now().minusSeconds(1)).where(Sql.equalTo(BLOB_DELETION_LOCATION, StorageService.DEFAULT_LOCATION)).execute();
			assertEquals(4, store.processDeletions());
			for (String digest : this.existing) {
				assertFalse(Files.exists(source.path(digest)));
			}
			assertEquals(0, this.database.from(BLOB_DELETIONS).select().count());

			// Moving everything back schedules the deletion of the copies in the second location
			StorageMigrationEntity back = migrations.start(MigrationRequest.builder().source(target.id()).target(StorageService.DEFAULT_LOCATION).build(), "admin");
			this.await(migrations, back.id(), StorageMigrationService.COMPLETED);
			assertEquals(4, storage.blobUsage(StorageService.DEFAULT_LOCATION).blobs());
			assertEquals(4, this.database.from(BLOB_DELETIONS).select().where(Sql.equalTo(BLOB_DELETION_LOCATION, target.id())).count());
		} finally {
			migrations.close();
			storage.close();
		}
	}

	@Test
	@Order(3)
	void failsWithTheBlobsThatCouldNotBeMovedAndResumesInterruptedMigrations() throws Exception {
		this.reset();
		StorageService storage = new StorageService(this.database, this.storagePath);
		storage.load();
		BlobStore store = this.blobStore(storage);
		SettingsService settings = new SettingsService(this.database);
		settings.load();
		StorageMigrationService migrations = new StorageMigrationService(this.database, storage, store, settings, Duration.ZERO);
		try {
			StorageLocationEntity third = storage.create("third", LocalLocationConfig.builder().path(Files.createDirectories(directory.resolve("third")).toString()).build(), "admin");
			storage.setWriteTarget(StorageService.DEFAULT_LOCATION);
			LocalStorageBackend source = (LocalStorageBackend) storage.backend(StorageService.DEFAULT_LOCATION);
			String corrupt = this.existing.getFirst();
			byte[] original = Files.readAllBytes(source.path(corrupt));
			Files.writeString(source.path(corrupt), "corrupted on disk");

			StorageMigrationEntity started = migrations.start(MigrationRequest.builder().source(StorageService.DEFAULT_LOCATION).target(third.id()).build(), "admin");
			StorageMigrationEntity failed = this.await(migrations, started.id(), StorageMigrationService.FAILED);
			assertEquals(1, failed.failedBlobs());
			assertTrue(Objects.requireNonNull(failed.lastError()).contains(corrupt), failed.lastError());
			assertEquals(StorageService.DEFAULT_LOCATION, Objects.requireNonNull(store.index().find(corrupt)).location(), "a blob that failed stays in the source");
			assertEquals(1, storage.blobUsage(StorageService.DEFAULT_LOCATION).blobs());
			assertFalse(Files.exists(source.path(this.existing.get(1))), "without a delay the source copies are deleted right away");

			// A migration that was running when the server stopped continues after the start
			Files.write(source.path(corrupt), original);
			storage.setState(StorageService.DEFAULT_LOCATION, StorageService.DRAINING);
			StorageMigrationEntity interrupted = new StorageMigrationEntity(UUID.randomUUID().toString(), StorageService.DEFAULT_LOCATION, third.id(), StorageMigrationService.RUNNING,
				StorageService.READ_ONLY, 1, original.length, 0, 0, 0, null, true, "admin", Instant.now(), Instant.now(), null);
			this.database.from(STORAGE_MIGRATIONS).insert(interrupted).execute();
			migrations.resumeInterrupted();
			StorageMigrationEntity resumed = this.await(migrations, interrupted.id(), StorageMigrationService.COMPLETED);
			assertEquals(1, resumed.movedBlobs());
			assertEquals(third.id(), Objects.requireNonNull(store.index().find(corrupt)).location());
			assertEquals(StorageService.READ_ONLY, Objects.requireNonNull(storage.get(StorageService.DEFAULT_LOCATION)).state(), "the state from before the migration is restored");

			// Pause, resume and cancel
			storage.update(StorageService.DEFAULT_LOCATION, null, null, StorageService.ACTIVE);
			StorageMigrationEntity next = migrations.start(MigrationRequest.builder().source(third.id()).target(StorageService.DEFAULT_LOCATION).build(), "admin");
			boolean pausing;
			try {
				migrations.pause(next.id());
				pausing = true;
			} catch (IllegalArgumentException e) {
				// The single blob was moved before the pause
				pausing = false;
			}
			if (pausing && !StorageMigrationService.COMPLETED.equals(Objects.requireNonNull(migrations.get(next.id())).state())) {
				this.await(migrations, next.id(), StorageMigrationService.PAUSED);
				assertEquals(StorageService.DRAINING, Objects.requireNonNull(storage.get(third.id())).state(), "a paused migration keeps its source draining");
				migrations.resume(next.id());
				this.await(migrations, next.id(), StorageMigrationService.COMPLETED);
			}
			assertThrows(IllegalArgumentException.class, () -> migrations.cancel(next.id()), "a completed migration can not be cancelled");
		} finally {
			migrations.close();
			storage.close();
		}
	}

	@Test
	@Order(4)
	void rejectsLocationsThatStoreToTheSamePlace() throws Exception {
		this.reset();
		StorageService storage = new StorageService(this.database, this.storagePath);
		storage.load();
		Path shared = Files.createDirectories(directory.resolve("shared"));
		Path link = Files.createSymbolicLink(directory.resolve("shared-link"), shared);
		StorageLocationEntity location = storage.create("shared", LocalLocationConfig.builder().path(shared.toString()).build(), "admin");
		try {
			assertThrows(IllegalArgumentException.class, () -> storage.create("linked", LocalLocationConfig.builder().path(link.toString()).build(), "admin"), "a link to the directory of another location");
			// ARTIFACTORY_STORAGE_PATH changed to the path of another location, the default location would store to the same place
			StorageService changed = new StorageService(this.database, shared);
			IllegalStateException e = assertThrows(IllegalStateException.class, changed::load);
			assertTrue(Objects.requireNonNull(e.getMessage()).contains("shared"), e.getMessage());
		} finally {
			storage.delete(location.id());
			storage.close();
		}
	}
}
