package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.IntegrityProblemEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A file whose stored content does not match its record.<br>
 *
 * @param kind {@code missing} (the blob does not exist), {@code unreadable} (the blob can not be read), {@code size} (the blob has another size) or {@code digest} (the content has another sha256)
 * @param sha256 The sha256 the file record names
 * @param expectedSize The size the file record names
 * @param actualSize The size of the blob, null if it is missing
 * @param actualSha256 The sha256 of the content, null if it was not read
 * @param detectedAt When the problem was found first
 * @param checkedAt When the problem was confirmed last
 * @param refetchable Whether the file is a cached file of a remote repository that can be fetched from the upstream again
 */
public record IntegrityProblemResponse(
	@NonNull String repository,
	@NonNull String path,
	@NonNull String kind,
	@NonNull String sha256,
	long expectedSize,
	@Nullable Long actualSize,
	@Nullable String actualSha256,
	@NonNull Instant detectedAt,
	@NonNull Instant checkedAt,
	boolean refetchable
) {
	
	@NonNull
	public static IntegrityProblemResponse of(@NonNull IntegrityProblemEntity entity, @NonNull String repository, boolean refetchable) {
		return new IntegrityProblemResponse(repository, entity.path(), entity.kind(), entity.sha256(), entity.expectedSize(), entity.actualSize(), entity.actualSha256(),
			entity.detectedAt(), entity.checkedAt(), refetchable);
	}
}
