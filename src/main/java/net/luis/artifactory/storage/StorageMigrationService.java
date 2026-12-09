package net.luis.artifactory.storage;

import net.luis.artifactory.database.entity.BlobEntity;
import net.luis.artifactory.database.entity.StorageLocationEntity;
import net.luis.artifactory.database.entity.StorageMigrationEntity;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingsService;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static net.luis.artifactory.database.Tables.*;

/**
 * Moves all blobs of one storage location to another one in the background.<br>
 * <p>
 *     A migration runs on a thread of its own with a pool of {@link #PARALLELISM} workers, it is no scheduled job and never takes one of the job slots,
 *     so a long migration does not delay the maintenance. While it runs, its source is {@value StorageService#DRAINING}: its blobs can still be read
 *     but no blob is written to it. Every blob is copied, optionally read back and compared, recorded in the target and its source copy is
 *     deleted after the orphan grace period, a reader may have opened it just before (see {@link BlobStore#move}).
 * </p>
 * <p>
 *     The progress is stored after every batch, a migration that was running when the server stopped continues after the start.
 *     A blob that failed is retried once at the end, the migration then ends as {@value #COMPLETED} or as {@value #FAILED} with the digests that were left.
 *     Only one migration at a time may use a location.
 * </p>
 */
public class StorageMigrationService implements AutoCloseable {

	private static final Logger LOGGER = LoggerFactory.getLogger(StorageMigrationService.class);
	public static final String QUEUED = "queued";
	public static final String RUNNING = "running";
	public static final String PAUSED = "paused";
	public static final String COMPLETED = "completed";
	public static final String FAILED = "failed";
	public static final String CANCELLED = "cancelled";
	private static final List<String> ACTIVE_STATES = List.of(QUEUED, RUNNING, PAUSED);
	public static final Setting<Long> PARALLELISM = Setting.number("storage.migration.parallelism", "Storage", "Migration parallelism",
		"Blobs a storage migration copies at the same time, applies to migrations started or resumed afterwards", 2L, 1, 16, "");
	public static final Setting<Long> MAX_BYTES_PER_SECOND = Setting.number("storage.migration.max-bytes-per-second", "Storage", "Migration bandwidth limit",
		"Bytes per second all running storage migrations together read at most, 0 for no limit", 0L, 0, Long.MAX_VALUE, "bytes");
	private static final int BATCH_SIZE = 100;
	private static final int MAX_LISTED_FAILURES = 20;
	/**
	 * Passes over the blobs of the source, a further pass only runs while the previous one moved blobs and some are left.<br>
	 */
	private static final int MAX_PASSES = 5;
	private static final String INDEX_FAILURE = "index";
	private static final int MAX_ERROR_LENGTH = 4000;
	private final SqlDatabase database;
	private final StorageService storage;
	private final BlobStore blobs;
	private final SettingsService settings;
	private final Duration deletionDelay;
	private final BandwidthLimiter limiter;
	private final ExecutorService coordinators = Executors.newCachedThreadPool(Thread.ofPlatform().name("storage-migration-", 1).daemon().factory());
	private final Map<String, Run> runs = new ConcurrentHashMap<>();
	private volatile boolean closed;

	/**
	 * @param deletionDelay How long the source copy of a moved blob is kept, the orphan grace period
	 */
	public StorageMigrationService(@NonNull SqlDatabase database, @NonNull StorageService storage, @NonNull BlobStore blobs, @NonNull SettingsService settings, @NonNull Duration deletionDelay) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.storage = Objects.requireNonNull(storage, "Storage service must not be null");
		this.blobs = Objects.requireNonNull(blobs, "Blob store must not be null");
		this.settings = Objects.requireNonNull(settings, "Settings must not be null");
		this.deletionDelay = Objects.requireNonNull(deletionDelay, "Deletion delay must not be null");
		settings.register(PARALLELISM);
		settings.register(MAX_BYTES_PER_SECOND);
		this.limiter = new BandwidthLimiter(() -> Objects.requireNonNullElse(this.settings.get(MAX_BYTES_PER_SECOND), 0L));
	}

	@Nullable
	private static String truncate(@Nullable String value) {
		return value == null || value.length() <= MAX_ERROR_LENGTH ? value : value.substring(0, MAX_ERROR_LENGTH);
	}

	/**
	 * Continues the migrations that were queued or running when the server stopped.<br>
	 */
	public void resumeInterrupted() throws SqlException {
		for (StorageMigrationEntity migration : this.database.from(STORAGE_MIGRATIONS).select().where(Sql.in(MIGRATION_STATE, QUEUED, RUNNING)).fetch()) {
			LOGGER.info("Continuing the storage migration from {} to {}", this.storage.name(migration.source()), this.storage.name(migration.target()));
			this.submit(migration.id());
		}
	}

	/**
	 * All migrations, the newest first.<br>
	 */
	@NonNull
	public List<StorageMigrationEntity> list() throws SqlException {
		return this.database.from(STORAGE_MIGRATIONS).select().orderBy(MIGRATION_CREATED_AT.descending()).fetch();
	}

	@Nullable
	public StorageMigrationEntity get(@NonNull String id) throws SqlException {
		return this.database.from(STORAGE_MIGRATIONS).select().where(Sql.equalTo(MIGRATION_ID, id)).fetchOneOrNull();
	}

	/**
	 * The migration that is queued, running or paused with the location as source or target, null if there is none.<br>
	 */
	@Nullable
	public StorageMigrationEntity active(@NonNull String location) throws SqlException {
		return this.database.from(STORAGE_MIGRATIONS).select()
			.where(SqlCondition.allOf(Sql.in(MIGRATION_STATE, ACTIVE_STATES.toArray(String[]::new)), SqlCondition.anyOf(Sql.equalTo(MIGRATION_SOURCE, location), Sql.equalTo(MIGRATION_TARGET, location))))
			.fetchFirst().orElse(null);
	}

	/**
	 * The transfer rate of a running migration since it was started or resumed.<br>
	 *
	 * @return The bytes per second, null if the migration is not running in this process
	 */
	@Nullable
	public Long bytesPerSecond(@NonNull String id) {
		Run run = this.runs.get(id);
		if (run == null) {
			return null;
		}
		long millis = Duration.between(run.started, Instant.now()).toMillis();
		return millis < 1000 ? null : run.bytes.get() * 1000 / millis;
	}

	/**
	 * Starts a migration, the source becomes {@value StorageService#DRAINING}. A source that is the write target hands that over to the target,
	 * no new blob may be written to a draining location.<br>
	 *
	 * @throws IllegalArgumentException If a location is unknown, the target is not active or a location is used by another migration
	 */
	@NonNull
	public synchronized StorageMigrationEntity start(@NonNull MigrationRequest request, @Nullable String actor) throws SqlException {
		StorageLocationEntity source = this.storage.get(request.source());
		StorageLocationEntity target = this.storage.get(request.target());
		if (source == null) {
			throw new IllegalArgumentException("Unknown source location " + request.source());
		}
		if (target == null) {
			throw new IllegalArgumentException("Unknown target location " + request.target());
		}
		if (!StorageService.ACTIVE.equals(target.state())) {
			throw new IllegalArgumentException("The target location must be active, " + target.name() + " is " + target.state());
		}
		for (StorageLocationEntity location : List.of(source, target)) {
			StorageMigrationEntity active = this.active(location.id());
			if (active != null) {
				throw new IllegalArgumentException("The location " + location.name() + " is used by the " + active.state() + " migration " + active.id());
			}
		}
		if (StorageService.DRAINING.equals(source.state())) {
			throw new IllegalArgumentException("The source location is draining already");
		}
		this.storage.requireActivatable(target.id(), true);
		StorageService.BlobUsage usage = this.storage.blobUsage(source.id());
		Instant now = Instant.now();
		StorageMigrationEntity migration = new StorageMigrationEntity(UUID.randomUUID().toString(), source.id(), target.id(), QUEUED, source.state(), usage.blobs(), usage.bytes(),
			0, 0, 0, null, request.verify(), actor, now, null, null);
		this.database.from(STORAGE_MIGRATIONS).insert(migration).execute();
		if (source.writeTarget()) {
			this.storage.setWriteTarget(target.id());
		}
		this.storage.setState(source.id(), StorageService.DRAINING);
		this.submit(migration.id());
		return migration;
	}

	/**
	 * Pauses a running or queued migration after the blobs in progress, its source stays draining.<br>
	 *
	 * @throws IllegalArgumentException If the migration is not queued or running
	 */
	@NonNull
	public synchronized StorageMigrationEntity pause(@NonNull String id) throws SqlException {
		StorageMigrationEntity migration = this.require(id);
		if (!RUNNING.equals(migration.state()) && !QUEUED.equals(migration.state())) {
			throw new IllegalArgumentException("Only a queued or running migration can be paused, it is " + migration.state());
		}
		Run run = this.runs.get(id);
		if (run != null) {
			run.stop = PAUSED;
		} else {
			this.setState(id, PAUSED, null);
		}
		return this.require(id);
	}

	/**
	 * Continues a paused migration with the blobs that are still in the source.<br>
	 *
	 * @throws IllegalArgumentException If the migration is not paused
	 */
	@NonNull
	public synchronized StorageMigrationEntity resume(@NonNull String id) throws SqlException {
		StorageMigrationEntity migration = this.require(id);
		if (!PAUSED.equals(migration.state())) {
			throw new IllegalArgumentException("Only a paused migration can be resumed, it is " + migration.state());
		}
		if (this.runs.containsKey(id)) {
			throw new IllegalArgumentException("The migration is still pausing, retry in a moment");
		}
		StorageLocationEntity target = this.storage.get(migration.target());
		if (target == null || !StorageService.ACTIVE.equals(target.state())) {
			throw new IllegalArgumentException("The target location must be active to resume the migration");
		}
		this.storage.requireActivatable(target.id(), true);
		this.setState(id, QUEUED, null);
		this.submit(id);
		return this.require(id);
	}

	/**
	 * Cancels a migration, the blobs moved so far stay in the target and the source gets its state from before the migration back.<br>
	 *
	 * @throws IllegalArgumentException If the migration ended already
	 */
	@NonNull
	public synchronized StorageMigrationEntity cancel(@NonNull String id) throws SqlException {
		StorageMigrationEntity migration = this.require(id);
		if (!ACTIVE_STATES.contains(migration.state())) {
			throw new IllegalArgumentException("The migration ended already, it is " + migration.state());
		}
		Run run = this.runs.get(id);
		if (run != null) {
			run.stop = CANCELLED;
		} else {
			this.finish(migration, CANCELLED, migration.lastError());
		}
		return this.require(id);
	}

	@NonNull
	private StorageMigrationEntity require(@NonNull String id) throws SqlException {
		StorageMigrationEntity migration = this.get(id);
		if (migration == null) {
			throw new NoSuchElementException("No such migration: " + id);
		}
		return migration;
	}

	private void setState(@NonNull String id, @NonNull String state, @Nullable Instant finishedAt) throws SqlException {
		this.database.from(STORAGE_MIGRATIONS).update().set(MIGRATION_STATE, state).set(MIGRATION_FINISHED_AT, finishedAt).where(Sql.equalTo(MIGRATION_ID, id)).execute();
	}

	/**
	 * Ends a migration and gives the source its state from before the migration back.<br>
	 */
	private void finish(@NonNull StorageMigrationEntity migration, @NonNull String state, @Nullable String error) throws SqlException {
		this.database.from(STORAGE_MIGRATIONS).update()
			.set(MIGRATION_STATE, state)
			.set(MIGRATION_LAST_ERROR, truncate(error))
			.set(MIGRATION_FINISHED_AT, Instant.now())
			.where(Sql.equalTo(MIGRATION_ID, migration.id()))
			.execute();
		this.storage.setState(migration.source(), migration.sourceState());
	}

	private void submit(@NonNull String id) {
		if (this.closed) {
			return;
		}
		Run run = new Run();
		if (this.runs.putIfAbsent(id, run) != null) {
			return;
		}
		try {
			this.coordinators.execute(() -> {
				try {
					this.execute(id, run);
				} catch (Exception e) {
					LOGGER.error("Storage migration {} failed", id, e);
				} finally {
					this.runs.remove(id);
				}
			});
		} catch (RejectedExecutionException e) {
			this.runs.remove(id);
		}
	}

	private void execute(@NonNull String id, @NonNull Run run) throws SqlException {
		StorageMigrationEntity migration = this.require(id);
		if (!QUEUED.equals(migration.state()) && !RUNNING.equals(migration.state())) {
			return;
		}
		this.database.from(STORAGE_MIGRATIONS).update()
			.set(MIGRATION_STATE, RUNNING)
			.set(MIGRATION_STARTED_AT, Objects.requireNonNullElseGet(migration.startedAt(), Instant::now))
			.set(MIGRATION_FAILED_BLOBS, 0L)
			.where(Sql.equalTo(MIGRATION_ID, id))
			.execute();
		long parallelism = Objects.requireNonNullElse(this.settings.get(PARALLELISM), 2L);
		ExecutorService workers = Executors.newFixedThreadPool((int) parallelism, Thread.ofPlatform().name("storage-migration-worker-", 1).daemon().factory());
		Map<String, String> failures = new LinkedHashMap<>();
		AtomicLong movedBlobs = new AtomicLong(migration.movedBlobs());
		AtomicLong movedBytes = new AtomicLong(migration.movedBytes());
		Duration deleteAfter = this.deletionDelay;
		try {
			// A blob recorded in the source after the cursor passed its digest is moved by a further pass
			for (int pass = 0; pass < MAX_PASSES && run.stop == null && !this.closed && !failures.containsKey(INDEX_FAILURE); pass++) {
				long movedBefore = movedBlobs.get();
				String after = null;
				while (run.stop == null && !this.closed) {
					List<String> batch;
					try {
						List<BlobEntity> page = this.blobs.index().list(migration.source(), after, BATCH_SIZE);
						if (page.isEmpty()) {
							break;
						}
						after = page.getLast().sha256();
						batch = page.stream().map(BlobEntity::sha256).filter(sha256 -> !failures.containsKey(sha256)).toList();
					} catch (IOException e) {
						failures.put(INDEX_FAILURE, e.getMessage());
						break;
					}
					this.moveAll(workers, migration, batch, deleteAfter, run, movedBlobs, movedBytes, failures);
					this.progress(id, movedBlobs.get(), movedBytes.get(), failures);
				}
				if (movedBlobs.get() == movedBefore || this.remaining(migration.source(), failures).isEmpty()) {
					break;
				}
			}
			// Every blob that failed is retried once
			if (run.stop == null && !this.closed && !failures.isEmpty() && !failures.containsKey(INDEX_FAILURE)) {
				List<String> retry = List.copyOf(failures.keySet());
				failures.clear();
				this.moveAll(workers, migration, retry, deleteAfter, run, movedBlobs, movedBytes, failures);
				this.progress(id, movedBlobs.get(), movedBytes.get(), failures);
			}
			// Completed only means that the source holds no blob any more
			if (run.stop == null && !this.closed && !failures.containsKey(INDEX_FAILURE)) {
				for (String sha256 : this.remaining(migration.source(), failures)) {
					failures.put(sha256, "recorded in the source while the migration ran");
				}
				this.progress(id, movedBlobs.get(), movedBytes.get(), failures);
			}
		} finally {
			workers.shutdownNow();
		}
		if (this.closed) {
			// Continued after the next start
			return;
		}
		// A resume is accepted again once the paused state is visible
		this.runs.remove(id, run);
		if (PAUSED.equals(run.stop)) {
			this.setState(id, PAUSED, null);
			LOGGER.info("Paused the storage migration from {} to {}", this.storage.name(migration.source()), this.storage.name(migration.target()));
		} else if (CANCELLED.equals(run.stop)) {
			this.finish(migration, CANCELLED, describe(failures));
			LOGGER.info("Cancelled the storage migration from {} to {}", this.storage.name(migration.source()), this.storage.name(migration.target()));
		} else if (failures.isEmpty()) {
			this.finish(migration, COMPLETED, null);
			LOGGER.info("Completed the storage migration from {} to {}, {} blobs moved", this.storage.name(migration.source()), this.storage.name(migration.target()), movedBlobs.get());
		} else {
			this.finish(migration, FAILED, failures.size() + " blobs were left in the source: " + describe(failures));
			LOGGER.warn("The storage migration from {} to {} left {} blobs in the source", this.storage.name(migration.source()), this.storage.name(migration.target()), failures.size());
		}
	}

	/**
	 * The blobs still recorded in the source that did not fail, at most one batch.<br>
	 */
	@NonNull
	private List<String> remaining(@NonNull String source, @NonNull Map<String, String> failures) {
		try {
			List<String> remaining = new ArrayList<>();
			String after = null;
			while (remaining.size() < BATCH_SIZE) {
				List<BlobEntity> page = this.blobs.index().list(source, after, BATCH_SIZE);
				if (page.isEmpty()) {
					break;
				}
				after = page.getLast().sha256();
				page.stream().map(BlobEntity::sha256).filter(sha256 -> !failures.containsKey(sha256)).forEach(remaining::add);
			}
			return remaining;
		} catch (IOException e) {
			LOGGER.warn("Failed to list the blobs left in the source of a storage migration", e);
			return List.of();
		}
	}
	
	@Nullable
	private static String describe(@NonNull Map<String, String> failures) {
		if (failures.isEmpty()) {
			return null;
		}
		StringJoiner joiner = new StringJoiner(", ");
		failures.entrySet().stream().limit(MAX_LISTED_FAILURES).forEach(entry -> joiner.add(entry.getKey() + " (" + entry.getValue() + ")"));
		if (failures.size() > MAX_LISTED_FAILURES) {
			joiner.add("and " + (failures.size() - MAX_LISTED_FAILURES) + " more");
		}
		return joiner.toString();
	}

	private void moveAll(@NonNull ExecutorService workers, @NonNull StorageMigrationEntity migration, @NonNull List<String> digests, @NonNull Duration deleteAfter, @NonNull Run run,
						 @NonNull AtomicLong movedBlobs, @NonNull AtomicLong movedBytes, @NonNull Map<String, String> failures) {
		Map<String, Future<Long>> futures = new LinkedHashMap<>();
		for (String sha256 : digests) {
			futures.put(sha256, workers.submit(() -> this.blobs.move(sha256, migration.source(), migration.target(), migration.verify(), deleteAfter, this.limiter)));
		}
		for (Map.Entry<String, Future<Long>> entry : futures.entrySet()) {
			try {
				long size = entry.getValue().get();
				// A blob that was deleted or moved concurrently counts as moved, it is not in the source any more
				movedBlobs.incrementAndGet();
				if (size > 0) {
					movedBytes.addAndGet(size);
					run.bytes.addAndGet(size);
				}
			} catch (ExecutionException e) {
				Throwable cause = Objects.requireNonNullElse(e.getCause(), e);
				failures.put(entry.getKey(), Objects.requireNonNullElse(cause.getMessage(), cause.getClass().getSimpleName()));
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				failures.put(entry.getKey(), "interrupted");
			}
		}
	}

	private void progress(@NonNull String id, long movedBlobs, long movedBytes, @NonNull Map<String, String> failures) throws SqlException {
		this.database.from(STORAGE_MIGRATIONS).update()
			.set(MIGRATION_MOVED_BLOBS, movedBlobs)
			.set(MIGRATION_MOVED_BYTES, movedBytes)
			.set(MIGRATION_FAILED_BLOBS, (long) failures.size())
			.set(MIGRATION_LAST_ERROR, truncate(describe(failures)))
			.where(Sql.equalTo(MIGRATION_ID, id))
			.execute();
	}

	/**
	 * Stops the running migrations, they stay running in the database and continue after the next start.<br>
	 */
	@Override
	public void close() {
		this.closed = true;
		this.coordinators.shutdownNow();
	}

	/**
	 * A migration running in this process.<br>
	 */
	private static final class Run {

		private final Instant started = Instant.now();
		private final AtomicLong bytes = new AtomicLong();
		private volatile @Nullable String stop;
	}
}
