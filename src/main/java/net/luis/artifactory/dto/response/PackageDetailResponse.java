package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * One package with its versions, tags, all files of all versions and their downloads.<br>
 *
 * @param downloads The downloads of all files of the package
 * @param lastDownloadedAt When a file of the package was downloaded last, null if none was downloaded
 * @param vulnerabilities The open vulnerabilities of the versions, null if no version was scanned
 */
public record PackageDetailResponse(
	@NonNull String name,
	@NonNull List<PackageResponse.VersionResponse> versions,
	@NonNull Map<String, String> tags,
	@NonNull List<FileResponse> files,
	long downloads,
	@Nullable Instant lastDownloadedAt,
	@Nullable VulnerabilitySummaryResponse vulnerabilities
) {}
