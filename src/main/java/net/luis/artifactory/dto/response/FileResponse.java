package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.repository.DownloadStats;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

public record FileResponse(
	@NonNull String repository,
	@NonNull String path,
	@Nullable String packageName,
	@Nullable String version,
	long size,
	@NonNull String sha256,
	@NonNull String sha1,
	@NonNull String md5,
	@NonNull String contentType,
	@NonNull Instant createdAt,
	@Nullable String createdBy,
	long downloads,
	@Nullable Instant lastDownloadedAt
) {
	
	@NonNull
	public static FileResponse of(@NonNull FileEntity entity, @NonNull String repository, @NonNull DownloadStats downloads) {
		return new FileResponse(repository, entity.path(), entity.packageName(), entity.version(), entity.size(), entity.sha256(), entity.sha1(), entity.md5(), entity.contentType(), entity.createdAt(), entity.createdBy(),
			downloads.count(), downloads.lastDownloadedAt());
	}
}
