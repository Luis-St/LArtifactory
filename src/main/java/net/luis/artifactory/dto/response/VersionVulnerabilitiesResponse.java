package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * The vulnerabilities of a package version.<br>
 *
 * @param scanned Whether the version is scanned, false while the scan is disabled for the repository or the type has no OSV ecosystem
 * @param scannedAt When the version was scanned last, null if it was never scanned
 * @param ecosystem The OSV ecosystem the version was queried in, for an image that of its distribution, null if nothing in the version is known to OSV
 * @param minSeverity The lowest severity the repository shows, {@code all} for every vulnerability
 * @param findings The open and the resolved vulnerabilities, the most severe first
 */
public record VersionVulnerabilitiesResponse(
	boolean scanned,
	@Nullable Instant scannedAt,
	@Nullable String ecosystem,
	@NonNull String minSeverity,
	@NonNull List<VulnerabilityFindingResponse> findings
) {}
