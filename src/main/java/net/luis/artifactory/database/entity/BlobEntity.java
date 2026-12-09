package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

import java.time.Instant;

/**
 * A stored blob and the storage location that holds its content.<br>
 *
 * @param sha256 The sha256 digest of the content
 * @param location The id of the storage location
 * @param size The size of the content in bytes
 * @param storedAt When the content was last stored, refreshed when the same content is stored again, the start of the orphan grace period
 */
public record BlobEntity(
	@NonNull String sha256,
	@NonNull String location,
	long size,
	@NonNull Instant storedAt
) {}
