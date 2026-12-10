package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

import java.time.Instant;

/**
 * The last access of a cached file of a remote repository, used by the expiry of the cache.<br>
 *
 * @param repository The repository of the file
 * @param path The path of the file
 * @param lastAccessedAt When the file was served last, by any request that was answered from the cache
 */
public record CacheAccessEntity(
	@NonNull String repository,
	@NonNull String path,
	@NonNull Instant lastAccessedAt
) {}
