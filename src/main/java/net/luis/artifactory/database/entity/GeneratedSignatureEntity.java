package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

import java.time.Instant;

/**
 * A detached signature the server created for a stored file of a repository that signs its artifacts, created on the first request of the signature.<br>
 *
 * @param repository The name of the repository
 * @param path The path of the signed file, the signature is served at the path with {@code .asc}
 * @param sha256 The digest of the signed content, a redeployed file gets a new signature
 * @param fingerprint The fingerprint of the key that signed, a replaced key signs again
 * @param signature The armored signature
 * @param createdAt When the signature was created
 */
public record GeneratedSignatureEntity(
	@NonNull String repository,
	@NonNull String path,
	@NonNull String sha256,
	@NonNull String fingerprint,
	@NonNull String signature,
	@NonNull Instant createdAt
) {}
