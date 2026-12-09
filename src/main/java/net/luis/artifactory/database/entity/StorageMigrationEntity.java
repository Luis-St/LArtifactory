package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A migration of all blobs of one storage location to another one.<br>
 *
 * @param id The unique id
 * @param source The id of the location the blobs are moved from
 * @param target The id of the location the blobs are moved to
 * @param state The state, {@code queued}, {@code running}, {@code paused}, {@code completed}, {@code failed} or {@code cancelled}
 * @param sourceState The state of the source location before the migration, restored once the migration ended
 * @param totalBlobs The number of blobs in the source location when the migration started
 * @param totalBytes The size of the blobs in the source location when the migration started
 * @param movedBlobs The number of blobs moved so far
 * @param movedBytes The size of the blobs moved so far
 * @param failedBlobs The number of blobs that could not be moved
 * @param lastError The last error, the digests that were left in the source location once the migration failed
 * @param verify Whether every copy is read back and compared with its digest before the blob moves
 * @param createdBy The administrator that started the migration
 * @param createdAt When the migration was started
 * @param startedAt When the migration first ran, null while it is queued
 * @param finishedAt When the migration ended, null while it did not end
 */
public record StorageMigrationEntity(
	@NonNull String id,
	@NonNull String source,
	@NonNull String target,
	@NonNull String state,
	@NonNull String sourceState,
	long totalBlobs,
	long totalBytes,
	long movedBlobs,
	long movedBytes,
	long failedBlobs,
	@Nullable String lastError,
	boolean verify,
	@Nullable String createdBy,
	@NonNull Instant createdAt,
	@Nullable Instant startedAt,
	@Nullable Instant finishedAt
) {}
