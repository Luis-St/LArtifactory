package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A storage location with its usage and health, the secrets of its configuration are never returned.<br>
 *
 * @param state {@code active}, {@code read_only} or {@code draining} (the source of a running migration)
 * @param writeTarget Whether new blobs are written to the location
 * @param blobCount The number of blobs recorded in the location
 * @param usedBytes The size of the blobs recorded in the location
 * @param freeBytes The free space of the file system behind the location, null if unknown
 * @param totalBytes The size of the file system behind the location, null if unknown
 * @param lastTest The result of the last test since the start, null if it was not tested
 * @param markerState The last check of the marker file in the root of the location: {@code verified}, {@code missing} (the location holds blobs but its root
 *                    has no marker, e.g. an unmounted share), {@code foreign} (the root holds the marker of another location) or {@code unreachable},
 *                    null if it was not checked since the start, only a verified location is read, written and swept
 * @param markerMessage What the check found
 * @param activeMigration The id of the queued, running or paused migration that uses the location, null if there is none
 * @param fullSweep The full sweep of the location, null if it was never swept or requested
 */
public record StorageLocationResponse(
	@NonNull String id,
	@NonNull String name,
	@NonNull String type,
	@NonNull String state,
	boolean writeTarget,
	@NonNull StorageLocationConfigResponse config,
	long blobCount,
	long usedBytes,
	@Nullable Long freeBytes,
	@Nullable Long totalBytes,
	@Nullable StorageTestResponse lastTest,
	@Nullable String markerState,
	@Nullable String markerMessage,
	@Nullable String activeMigration,
	@Nullable StorageSweepResponse fullSweep,
	@NonNull Instant createdAt,
	@Nullable String createdBy
) {}
