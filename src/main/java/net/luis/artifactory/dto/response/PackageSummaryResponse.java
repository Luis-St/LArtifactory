package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * A package of the cross repository package list with its versions, tags, the size of its files and their downloads.<br>
 *
 * @param lastDownloadedAt When a file of the package was downloaded last, null if none was downloaded
 * @param vulnerabilities The open vulnerabilities of the versions, null if no version was scanned
 */
public record PackageSummaryResponse(
	@NonNull String repository,
	@NonNull String type,
	@NonNull String name,
	@NonNull List<PackageResponse.VersionResponse> versions,
	@NonNull Map<String, String> tags,
	long files,
	long size,
	@Nullable Instant updatedAt,
	long downloads,
	@Nullable Instant lastDownloadedAt,
	@Nullable VulnerabilitySummaryResponse vulnerabilities
) {}
