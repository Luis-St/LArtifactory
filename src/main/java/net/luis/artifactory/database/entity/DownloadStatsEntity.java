package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

import java.time.Instant;

/**
 * The download statistics of one file.<br>
 *
 * @param repository The repository of the file
 * @param path The path of the file
 * @param count The number of downloads
 * @param lastDownloadedAt When the file was downloaded last
 */
public record DownloadStatsEntity(
	@NonNull String repository,
	@NonNull String path,
	long count,
	@NonNull Instant lastDownloadedAt
) {}
