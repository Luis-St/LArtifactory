package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

import java.time.Instant;

/**
 * The packages the vulnerability scan found in a blob, kept because the content of a blob never changes.<br>
 *
 * @param sha256 The digest of the blob
 * @param kind What the blob was read as, a layer, a Java archive or a Debian package
 * @param revision The revision of the analysis, a blob is read again once the analysis finds more
 * @param data The packages by file as json
 * @param analyzedAt When the blob was read
 */
public record BlobCatalogEntity(
	@NonNull String sha256,
	@NonNull String kind,
	long revision,
	@NonNull String data,
	@NonNull Instant analyzedAt
) {}
