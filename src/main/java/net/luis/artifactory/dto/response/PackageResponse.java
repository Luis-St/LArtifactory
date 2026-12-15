package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.PackageVersionEntity;
import net.luis.artifactory.repository.DownloadStats;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A package of one repository with its versions and tags.<br>
 *
 * @param downloads The downloads of all files of the package
 * @param lastDownloadedAt When a file of the package was downloaded last, null if none was downloaded
 * @param vulnerabilities The open vulnerabilities of the versions, null if no version was scanned
 */
public record PackageResponse(
	@NonNull String name,
	@NonNull List<VersionResponse> versions,
	@NonNull Map<String, String> tags,
	long downloads,
	@Nullable Instant lastDownloadedAt,
	@Nullable VulnerabilitySummaryResponse vulnerabilities
) {
	
	/**
	 * @param downloads The downloads of all files of the version
	 * @param lastDownloadedAt When a file of the version was downloaded last, null if none was downloaded
	 * @param vulnerabilities The open vulnerabilities of the version, null if it was not scanned
	 */
	public record VersionResponse(
		@NonNull String version,
		boolean yanked,
		@NonNull Instant createdAt,
		@Nullable String createdBy,
		long downloads,
		@Nullable Instant lastDownloadedAt,
		@Nullable VulnerabilitySummaryResponse vulnerabilities
	) {
		
		@NonNull
		public static VersionResponse of(@NonNull PackageVersionEntity entity, @NonNull DownloadStats downloads, @Nullable VulnerabilitySummaryResponse vulnerabilities) {
			return new VersionResponse(entity.version(), entity.yanked(), entity.createdAt(), entity.createdBy(), downloads.count(), downloads.lastDownloadedAt(), vulnerabilities);
		}
	}
}
