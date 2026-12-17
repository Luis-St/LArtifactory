package net.luis.artifactory.auth;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Objects;

/**
 * Encrypts the credentials the server stores to reach other systems, the upstream passwords, the secrets of storage locations and the signing secrets of webhooks.<br>
 * <p>
 *     The key is derived from the {@link Pepper}, which is kept outside the database, so a database dump alone does not expose these credentials.
 *     Values stored before the encryption was introduced are plain text, {@link #open} returns them unchanged and {@link #isSealed} tells them apart,
 *     so they are encrypted on the next start instead of becoming unreadable.
 * </p>
 */
public final class CredentialCipher {

	private static final Logger LOGGER = LoggerFactory.getLogger(CredentialCipher.class);
	private static final String PURPOSE = "stored-credential";
	private static final String PREFIX = "v1:";

	private final @Nullable Pepper pepper;

	private CredentialCipher(@Nullable Pepper pepper) {
		this.pepper = pepper;
	}

	@NonNull
	public static CredentialCipher of(@NonNull Pepper pepper) {
		return new CredentialCipher(Objects.requireNonNull(pepper, "Pepper must not be null"));
	}

	/**
	 * A cipher that stores the values as they are, only for tests that construct a service without a pepper.<br>
	 */
	@NonNull
	public static CredentialCipher plain() {
		return new CredentialCipher(null);
	}

	/**
	 * Encrypts a value for storage, a value that is already encrypted with this pepper is returned unchanged.<br>
	 *
	 * @return The encrypted value, null or empty if the value is
	 */
	@Nullable
	public String seal(@Nullable String value) {
		if (this.pepper == null || value == null || value.isEmpty() || this.isSealed(value)) {
			return value;
		}
		return this.pepper.encrypt(PURPOSE, value);
	}

	/**
	 * Decrypts a stored value, a value stored as plain text before the encryption was introduced is returned unchanged.<br>
	 * A value that looks encrypted but does not decrypt was encrypted with another pepper, it is returned unchanged as well,
	 * the system it belongs to then refuses it like a wrong password.<br>
	 */
	@Nullable
	public String open(@Nullable String value) {
		if (this.pepper == null || value == null || !value.startsWith(PREFIX)) {
			return value;
		}
		String decrypted = this.pepper.decrypt(PURPOSE, value);
		if (decrypted == null) {
			LOGGER.warn("A stored credential can not be decrypted, the password pepper changed since it was stored, set the credential again");
			return value;
		}
		return decrypted;
	}

	/**
	 * Whether the stored value is encrypted with this pepper, true without a pepper, which stores every value as it is.<br>
	 */
	public boolean isSealed(@Nullable String value) {
		if (this.pepper == null || value == null || value.isEmpty()) {
			return true;
		}
		return value.startsWith(PREFIX) && this.pepper.decrypt(PURPOSE, value) != null;
	}
}
