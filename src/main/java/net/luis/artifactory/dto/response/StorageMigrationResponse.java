package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.StorageMigrationEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A migration of the blobs of one storage location to another one.<br>
 *
 * @param state {@code queued}, {@code running}, {@code paused}, {@code completed}, {@code failed} or {@code cancelled}
 * @param totalBlobs The blobs in the source when the migration started
 * @param failedBlobs The blobs that failed in the current or last run
 * @param lastError The failed digests with their errors, for a failed migration the blobs left in the source
 * @param bytesPerSecond The transfer rate since the migration was started or resumed, null if it is not running
 * @param etaSeconds The estimated seconds until the migration ends, null if it is not running or the rate is unknown
 */
public record StorageMigrationResponse(
	@NonNull String id,
	@NonNull String source,
	@NonNull String sourceName,
	@NonNull String target,
	@NonNull String targetName,
	@NonNull String state,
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
	@Nullable Instant finishedAt,
	@Nullable Long bytesPerSecond,
	@Nullable Long etaSeconds
) {
	
	@NonNull
	public static StorageMigrationResponse of(@NonNull StorageMigrationEntity entity, @NonNull String sourceName, @NonNull String targetName, @Nullable Long bytesPerSecond) {
		Long eta = null;
		if (bytesPerSecond != null && bytesPerSecond > 0) {
			eta = Math.max(0, entity.totalBytes() - entity.movedBytes()) / bytesPerSecond;
		}
		return new StorageMigrationResponse(entity.id(), entity.source(), sourceName, entity.target(), targetName, entity.state(), entity.totalBlobs(), entity.totalBytes(), entity.movedBlobs(),
			entity.movedBytes(), entity.failedBlobs(), entity.lastError(), entity.verify(), entity.createdBy(), entity.createdAt(), entity.startedAt(), entity.finishedAt(),
			bytesPerSecond, eta);
	}
}
