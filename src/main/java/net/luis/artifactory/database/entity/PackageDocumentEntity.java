package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * The README and the LICENSE extracted from the files of a package version, a version without them has a row with empty documents,
 * so its files are not searched again on every view.<br>
 *
 * @param fingerprint The hash of the paths and digests of the files the documents were extracted from, they are extracted again once the files changed
 * @param readmeFormat {@code markdown} or {@code text}, null if the version has no README
 * @param licenseFormat {@code markdown} or {@code text}, null if the version has no LICENSE
 */
public record PackageDocumentEntity(
	@NonNull String repository,
	@NonNull String packageName,
	@NonNull String version,
	@NonNull String fingerprint,
	@Nullable String readmeName,
	@Nullable String readmeFormat,
	@Nullable String readme,
	boolean readmeTruncated,
	@Nullable String licenseName,
	@Nullable String licenseFormat,
	@Nullable String license,
	boolean licenseTruncated,
	@NonNull Instant extractedAt
) {}
