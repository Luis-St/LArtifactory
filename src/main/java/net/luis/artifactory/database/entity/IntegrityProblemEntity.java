package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A file whose stored content does not match its record, found by the integrity check, it is removed once the file is fine again or deleted.<br>
 *
 * @param repository The name of the repository
 * @param path The path of the file
 * @param sha256 The digest the file record names
 * @param kind {@code missing} (no blob), {@code size} (the blob has another size than the record) or {@code digest} (the content has another digest)
 * @param expectedSize The size the file record names
 * @param actualSize The size of the blob, null if it is missing
 * @param actualSha256 The digest of the content, null if it was not read
 * @param detectedAt When the problem was found first
 * @param checkedAt When the problem was confirmed last
 */
public record IntegrityProblemEntity(
	@NonNull String repository,
	@NonNull String path,
	@NonNull String sha256,
	@NonNull String kind,
	long expectedSize,
	@Nullable Long actualSize,
	@Nullable String actualSha256,
	@NonNull Instant detectedAt,
	@NonNull Instant checkedAt
) {}
