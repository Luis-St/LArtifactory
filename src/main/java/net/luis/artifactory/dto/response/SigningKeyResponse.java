package net.luis.artifactory.dto.response;

import net.luis.artifactory.repository.SigningKey;
import org.jspecify.annotations.NonNull;

import java.time.Instant;
import java.util.List;

/**
 * The public part of a signing key of the server, the key that signs the indexes of Debian repositories or the artifacts of Maven repositories.<br>
 *
 * @param purpose {@code Debian} or {@code Maven}
 * @param fingerprint The fingerprint of the primary key
 * @param signingFingerprint The fingerprint of the key that signs, a signing subkey or the primary key
 * @param path The path below the repository the public key is served at
 * @param publicKey The armored public key
 */
public record SigningKeyResponse(
	@NonNull String purpose,
	@NonNull String fingerprint,
	@NonNull String signingFingerprint,
	@NonNull List<String> userIds,
	@NonNull Instant createdAt,
	@NonNull String path,
	@NonNull String publicKey
) {
	
	@NonNull
	public static SigningKeyResponse of(@NonNull SigningKey key, @NonNull String path) {
		return new SigningKeyResponse(key.purpose().label(), key.fingerprint(), key.signingFingerprint(), key.userIds(), key.createdAt(), path, key.armoredPublicKey());
	}
}
