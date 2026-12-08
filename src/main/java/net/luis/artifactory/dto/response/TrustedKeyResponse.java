package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.TrustedKeyEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * A public key or certificate a repository trusts for the verification of signatures.<br>
 *
 * @param fingerprint The OpenPGP fingerprint, or the SHA-256 of the DER encoding of a PEM public key or certificate
 * @param kind {@code openpgp}, {@code cosign} or {@code x509}
 * @param userIds The user ids of an OpenPGP key or the subject of a certificate
 * @param expiresAt When the key or certificate expires, null if it does not expire
 * @param expired Whether it has expired, signatures made after the expiry are invalid
 * @param key The armored key or the PEM text
 */
public record TrustedKeyResponse(
	@NonNull String fingerprint,
	@NonNull String kind,
	@NonNull List<String> userIds,
	@Nullable Instant expiresAt,
	boolean expired,
	@NonNull Instant addedAt,
	@Nullable String addedBy,
	@NonNull String key
) {
	
	@NonNull
	public static TrustedKeyResponse of(@NonNull TrustedKeyEntity entity) {
		List<String> userIds = entity.userIds() == null ? List.of() : entity.userIds().lines().toList();
		return new TrustedKeyResponse(entity.fingerprint(), entity.kind(), userIds, entity.expiresAt(), entity.expiresAt() != null && entity.expiresAt().isBefore(Instant.now()),
			entity.addedAt(), entity.addedBy(), entity.key());
	}
}
