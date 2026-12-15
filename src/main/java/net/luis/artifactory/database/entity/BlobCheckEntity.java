package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * The last verification of a stored blob by the integrity check, a blob that was verified recently is skipped by the next runs.<br>
 *
 * @param sha256 The digest the blob is stored under
 * @param status The result, {@code ok}, {@code missing}, {@code corrupt} or {@code unreadable}
 * @param size The size of the blob on disk, null if it is missing
 * @param actualSha256 The digest of the content, null if it was not read or matched
 * @param checkedAt When the blob was verified
 */
public record BlobCheckEntity(
	@NonNull String sha256,
	@NonNull String status,
	@Nullable Long size,
	@Nullable String actualSha256,
	@NonNull Instant checkedAt
) {}
