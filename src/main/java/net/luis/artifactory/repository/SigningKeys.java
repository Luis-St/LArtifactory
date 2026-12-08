package net.luis.artifactory.repository;

import net.luis.artifactory.config.ServerConfig;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The OpenPGP keys of the server, one per {@linkplain SigningKey.Purpose purpose}.<br>
 * <p>
 *     Debian indexes and Maven artifacts are signed with different keys, so a key can be rotated or replaced for one ecosystem without the other:
 *     apt clients pin the Debian key with {@code signed-by}, Maven consumers pin the key of the artifacts in their own key lists.
 *     A key that exists (configured or generated before) is loaded at startup, so a broken key or a wrong passphrase stops the start,
 *     a key that does not exist yet is generated on first use.
 * </p>
 */
public class SigningKeys {
	
	private final ServerConfig config;
	private final Map<SigningKey.Purpose, SigningKey> keys = new ConcurrentHashMap<>();
	
	public SigningKeys(@NonNull ServerConfig config) {
		this.config = Objects.requireNonNull(config, "Config must not be null");
		for (SigningKey.Purpose purpose : new SigningKey.Purpose[] { SigningKey.Purpose.DEBIAN, SigningKey.Purpose.MAVEN }) {
			SigningKey key = SigningKey.loadExisting(purpose, this.configured(purpose), this.passphrase(purpose), config.storagePath());
			if (key != null) {
				this.keys.put(purpose, key);
			}
		}
	}
	
	@Nullable
	private String configured(SigningKey.@NonNull Purpose purpose) {
		return purpose == SigningKey.Purpose.DEBIAN ? this.config.debianSigningKey() : this.config.mavenSigningKey();
	}
	
	@Nullable
	private String passphrase(SigningKey.@NonNull Purpose purpose) {
		return purpose == SigningKey.Purpose.DEBIAN ? this.config.debianSigningPassphrase() : this.config.mavenSigningPassphrase();
	}
	
	/**
	 * The key of a purpose, generated on the first call if it is neither configured nor generated before.<br>
	 */
	@NonNull
	public SigningKey get(SigningKey.@NonNull Purpose purpose) {
		return this.keys.computeIfAbsent(purpose, _ -> SigningKey.load(purpose, this.configured(purpose), this.passphrase(purpose), this.config.storagePath()));
	}
	
	@NonNull
	public SigningKey debian() {
		return this.get(SigningKey.Purpose.DEBIAN);
	}
	
	@NonNull
	public SigningKey maven() {
		return this.get(SigningKey.Purpose.MAVEN);
	}
}
