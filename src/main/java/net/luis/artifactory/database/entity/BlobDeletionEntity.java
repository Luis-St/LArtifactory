package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

import java.time.Instant;

/**
 * A copy of a blob that is deleted later, the source copy of a blob that was migrated to another location.<br>
 * A reader may have opened the copy just before the blob moved, so it is only deleted once it is due.<br>
 *
 * @param sha256 The sha256 digest of the content
 * @param location The id of the storage location that holds the copy
 * @param dueAt When the copy is deleted
 */
public record BlobDeletionEntity(
	@NonNull String sha256,
	@NonNull String location,
	@NonNull Instant dueAt
) {}
