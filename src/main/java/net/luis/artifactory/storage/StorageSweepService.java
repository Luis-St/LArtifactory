package net.luis.artifactory.storage;

import net.luis.artifactory.database.entity.StorageSweepEntity;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingsService;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;

import static net.luis.artifactory.database.Tables.*;

/**
 * The full sweep of the storage locations, the job {@value #JOB}.<br>
 * <p>
 *     The orphan sweep of the maintenance job finds unreferenced blobs in the database alone. What only a listing of a location shows, content without a record,
 *     stray copies of blobs recorded in another location, blobs missing from their location and temporary files of uploads left by a crash,
 *     is found by this sweep, which lists a location one prefix directory {@code blobs/ab} at a time, see {@link BlobStore#sweepPrefix}.
 * </p>
 * <p>
 *     A new pass of a location starts once {@link #FULL_INTERVAL} passed since the start of its last pass or when an administrator requested one.
 *     A run continues the passes in progress until its time budget is used up, at least one prefix per location, and stores the progress after every prefix,
 *     so a large remote location is swept over several runs and a restart continues where the last run stopped.
 *     A location that can not be reached keeps its progress and is named in the summary, it never fails the job.
 * </p>
 */
public class StorageSweepService {

	private static final Logger LOGGER = LoggerFactory.getLogger(StorageSweepService.class);
	public static final String JOB = "storage-sweep";
	public static final long DEFAULT_FULL_INTERVAL_HOURS = 7 * 24;
	public static final Setting<Long> FULL_INTERVAL = Setting.number("storage.sweep.full-interval", "Storage", "Full sweep interval",
		"Hours between the starts of two full sweeps of a storage location, which list all its files to find stray copies, missing blobs and leftover temporary files, "
			+ "0 to only sweep a location when started by hand", DEFAULT_FULL_INTERVAL_HOURS, 0, 365 * 24, "hours");
	/**
	 * How long a run of the job continues the passes in progress, a pass that needs longer continues in the next run.<br>
	 */
	public static final Duration RUN_BUDGET = Duration.ofMinutes(10);
	private final SqlDatabase database;
	private final BlobLocations locations;
	private final BlobStore blobs;
	private final SettingsService settings;
	private final Duration runBudget;

	public StorageSweepService(@NonNull SqlDatabase database, @NonNull BlobLocations locations, @NonNull BlobStore blobs, @NonNull SettingsService settings) {
		this(database, locations, blobs, settings, RUN_BUDGET);
	}

	/**
	 * @param runBudget How long a run continues the passes in progress, every due location gets at least one prefix per run
	 */
	public StorageSweepService(@NonNull SqlDatabase database, @NonNull BlobLocations locations, @NonNull BlobStore blobs, @NonNull SettingsService settings, @NonNull Duration runBudget) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.locations = Objects.requireNonNull(locations, "Locations must not be null");
		this.blobs = Objects.requireNonNull(blobs, "Blob store must not be null");
		this.settings = Objects.requireNonNull(settings, "Settings must not be null");
		this.runBudget = Objects.requireNonNull(runBudget, "Run budget must not be null");
		settings.register(FULL_INTERVAL);
	}

	/**
	 * The prefix after the given one, null after the last one.<br>
	 */
	@Nullable
	static String nextPrefix(@NonNull String prefix) {
		int index = StorageBackend.PREFIXES.indexOf(prefix);
		return index < 0 || index + 1 >= StorageBackend.PREFIXES.size() ? null : StorageBackend.PREFIXES.get(index + 1);
	}

	/**
	 * The number of prefixes a pass in progress swept already.<br>
	 */
	public static int sweptPrefixes(@NonNull StorageSweepEntity sweep) {
		return sweep.nextPrefix() == null ? 0 : Math.max(0, StorageBackend.PREFIXES.indexOf(sweep.nextPrefix()));
	}

	/**
	 * The progress of the full sweep of a location, null if it was never swept or requested.<br>
	 */
	@Nullable
	public StorageSweepEntity get(@NonNull String location) throws SqlException {
		return this.database.from(STORAGE_SWEEPS).select().where(Sql.equalTo(SWEEP_LOCATION, location)).fetchOneOrNull();
	}

	/**
	 * The progress of the full sweeps of all locations that were swept or requested, by location id.<br>
	 */
	@NonNull
	public Map<String, StorageSweepEntity> list() throws SqlException {
		Map<String, StorageSweepEntity> result = new HashMap<>();
		for (StorageSweepEntity sweep : this.database.from(STORAGE_SWEEPS).select().fetch()) {
			result.put(sweep.location(), sweep);
		}
		return result;
	}

	/**
	 * Requests a full sweep of a location, it starts with the next run of the job unless a pass is in progress already, which then simply continues.<br>
	 *
	 * @return The progress of the sweep after the request
	 */
	@NonNull
	public StorageSweepEntity request(@NonNull String location) throws SqlException {
		StorageSweepEntity current = this.get(location);
		if (current != null && current.nextPrefix() != null) {
			return current;
		}
		StorageSweepEntity requested = current == null ? new StorageSweepEntity(location, null, true, null, null, 0, 0, 0)
			: new StorageSweepEntity(location, null, true, current.startedAt(), current.finishedAt(), current.deletedBlobs(), current.missingBlobs(), current.deletedParts());
		this.save(requested);
		return requested;
	}

	private void save(@NonNull StorageSweepEntity sweep) throws SqlException {
		this.database.from(STORAGE_SWEEPS).upsert(sweep, SWEEP_LOCATION).execute();
	}

	/**
	 * Whether a pass of the location runs in this run: one is in progress, was requested or the interval since the start of the last one passed.<br>
	 * A location that was never swept is due at once, unless automatic passes are turned off.<br>
	 */
	static boolean due(@Nullable StorageSweepEntity sweep, long intervalHours, @NonNull Instant now) {
		if (sweep != null && (sweep.nextPrefix() != null || sweep.requested())) {
			return true;
		}
		if (intervalHours <= 0) {
			return false;
		}
		return sweep == null || sweep.startedAt() == null || !sweep.startedAt().plus(Duration.ofHours(intervalHours)).isAfter(now);
	}

	/**
	 * Continues the passes in progress and starts the due ones until the time budget is used up.<br>
	 *
	 * @param check Whether a blob is referenced by a file
	 * @param cancelled Whether the run was cancelled, checked between two prefixes
	 * @return The summary of the run
	 */
	@NonNull
	public <X extends Exception> String run(BlobStore.@NonNull ReferenceCheck<X> check, @NonNull BooleanSupplier cancelled) throws X, SqlException {
		Instant deadline = Instant.now().plus(this.runBudget);
		long interval = Objects.requireNonNullElse(this.settings.get(FULL_INTERVAL), DEFAULT_FULL_INTERVAL_HOURS);
		List<String> lines = new ArrayList<>();
		List<String> unreachable = new ArrayList<>();
		for (String location : this.locations.locations()) {
			if (cancelled.getAsBoolean()) {
				break;
			}
			StorageSweepEntity sweep = this.get(location);
			if (!due(sweep, interval, Instant.now())) {
				continue;
			}
			if (sweep == null || sweep.nextPrefix() == null) {
				sweep = new StorageSweepEntity(location, StorageBackend.PREFIXES.getFirst(), false, Instant.now(), sweep == null ? null : sweep.finishedAt(), 0, 0, 0);
				this.save(sweep);
				LOGGER.info("Started the full sweep of storage location {}", this.locations.name(location));
			}
			String line = this.continueSweep(sweep, check, cancelled, deadline, unreachable);
			if (line != null) {
				lines.add(line);
			}
		}
		if (lines.isEmpty() && unreachable.isEmpty()) {
			return "No full sweep of a storage location was due";
		}
		StringBuilder summary = new StringBuilder(String.join(". ", lines));
		// An unreachable storage location never fails the job, its progress is kept and the summary names it
		if (!unreachable.isEmpty()) {
			summary.append(summary.isEmpty() ? "" : ". ").append("Skipped the unreachable storage locations ").append(String.join(", ", unreachable));
		}
		return summary.toString();
	}

	/**
	 * Sweeps the prefixes of a pass in progress until the deadline, at least one.<br>
	 *
	 * @return The summary line of the location, null if it could not be reached before any prefix was swept
	 */
	@Nullable
	private <X extends Exception> String continueSweep(@NonNull StorageSweepEntity start, BlobStore.@NonNull ReferenceCheck<X> check, @NonNull BooleanSupplier cancelled,
													   @NonNull Instant deadline, @NonNull List<String> unreachable) throws X, SqlException {
		String location = start.location();
		String name = this.locations.name(location);
		StorageSweepEntity sweep = start;
		int swept = 0;
		while (sweep.nextPrefix() != null) {
			if (swept > 0 && (cancelled.getAsBoolean() || !Instant.now().isBefore(deadline))) {
				break;
			}
			String prefix = sweep.nextPrefix();
			BlobStore.PrefixResult result;
			try {
				result = this.blobs.sweepPrefix(location, prefix, check, BlobStore.PART_MIN_AGE);
			} catch (IOException e) {
				LOGGER.warn("Stopped the full sweep of storage location {} at the prefix {}: {}", name, prefix, e.getMessage());
				unreachable.add(name + " (" + e.getMessage() + ")");
				break;
			}
			String next = nextPrefix(prefix);
			sweep = new StorageSweepEntity(location, next, false, sweep.startedAt(), next == null ? Instant.now() : sweep.finishedAt(),
				sweep.deletedBlobs() + result.deleted(), sweep.missingBlobs() + result.missing(), sweep.deletedParts() + result.parts());
			this.save(sweep);
			swept++;
		}
		if (swept == 0) {
			return null;
		}
		String counts = sweep.deletedBlobs() + " orphans and stray copies deleted, " + sweep.missingBlobs() + " blobs missing, " + sweep.deletedParts() + " leftover temporary files deleted";
		if (sweep.nextPrefix() == null) {
			if (sweep.missingBlobs() > 0) {
				LOGGER.warn("{} blobs recorded in storage location {} are missing from it", sweep.missingBlobs(), name);
			}
			return "Finished the full sweep of storage location " + name + ": " + counts;
		}
		return "Swept " + sweptPrefixes(sweep) + " of " + StorageBackend.PREFIXES.size() + " prefixes of storage location " + name + " so far, it continues in the next run: " + counts;
	}
}
