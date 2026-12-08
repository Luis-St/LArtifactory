package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A public key or certificate a repository trusts for the verification of signatures.<br>
 *
 * @param repository The name of the repository
 * @param fingerprint The fingerprint of the key, the OpenPGP fingerprint of the primary key or the SHA-256 of the DER encoding of a public key or certificate
 * @param kind {@code openpgp}, {@code cosign} (a PEM public key) or {@code x509} (a PEM certificate of Notation)
 * @param key The armored key or the PEM text as it was added
 * @param userIds The user ids of an OpenPGP key or the subject of a certificate, one per line, null if the key has none
 * @param expiresAt When the key or the certificate expires, null if it does not expire
 * @param addedAt When the key was added
 * @param addedBy The administrator that added it, null if unknown
 */
public record TrustedKeyEntity(
	@NonNull String repository,
	@NonNull String fingerprint,
	@NonNull String kind,
	@NonNull String key,
	@Nullable String userIds,
	@Nullable Instant expiresAt,
	@NonNull Instant addedAt,
	@Nullable String addedBy
) {}
