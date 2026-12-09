package net.luis.artifactory.storage;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.digest.BuiltinDigests;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.security.PublicKey;
import java.util.regex.Pattern;

/**
 * The SHA256 fingerprints of ssh host keys, in the form {@code ssh-keygen -l} and OpenSSH print them, e.g. {@code SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8}.<br>
 */
public final class HostKeys {
	
	private static final String PREFIX = "SHA256:";
	private static final Pattern FINGERPRINT = Pattern.compile("[A-Za-z0-9+/]{43}");
	
	private HostKeys() {}
	
	/**
	 * The fingerprint of a host key.<br>
	 */
	@NonNull
	public static String fingerprint(@NonNull PublicKey key) {
		return normalize(KeyUtils.getFingerPrint(BuiltinDigests.sha256, key));
	}
	
	/**
	 * The type of a host key, e.g. {@code ssh-ed25519}.<br>
	 */
	@NonNull
	public static String type(@NonNull PublicKey key) {
		String type = KeyUtils.getKeyType(key);
		return type == null ? key.getAlgorithm() : type;
	}
	
	/**
	 * Brings a fingerprint into its canonical form, the prefix {@code SHA256:} is added if missing and the base64 padding is removed.<br>
	 *
	 * @throws IllegalArgumentException If the value is no SHA256 fingerprint
	 */
	@NonNull
	public static String normalize(@Nullable String fingerprint) {
		if (fingerprint == null || fingerprint.isBlank()) {
			throw new IllegalArgumentException("The SHA256 fingerprint of the host key is required");
		}
		String value = fingerprint.strip();
		if (value.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
			value = value.substring(PREFIX.length());
		}
		while (value.endsWith("=")) {
			value = value.substring(0, value.length() - 1);
		}
		if (!FINGERPRINT.matcher(value).matches()) {
			throw new IllegalArgumentException("The host key fingerprint must be a SHA256 fingerprint like SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8");
		}
		return PREFIX + value;
	}
}
