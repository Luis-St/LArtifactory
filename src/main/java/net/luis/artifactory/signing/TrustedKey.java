package net.luis.artifactory.signing;

import net.luis.artifactory.repository.OpenPgpVerifier;
import org.bouncycastle.bcpg.ArmoredOutputStream;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A public key or certificate that verifies signatures, parsed from the text an administrator adds to a repository.<br>
 * <p>
 *     OpenPGP keys verify the detached signatures of Maven and PyPI, PEM public keys the signatures of cosign
 *     and PEM certificates the signatures of Notation, which carry the certificate chain of the signing key.
 * </p>
 *
 * @param kind {@link #OPENPGP}, {@link #COSIGN} or {@link #X509}
 * @param fingerprint The OpenPGP fingerprint of the primary key in upper case hex, or the SHA-256 of the DER encoding of a public key or certificate in lower case hex
 * @param text The armored key or the PEM text of this one key
 * @param userIds The user ids of an OpenPGP key or the subject of a certificate
 * @param expiresAt When the key or the certificate expires, null if it does not expire
 */
public record TrustedKey(@NonNull String kind, @NonNull String fingerprint, @NonNull String text, @NonNull List<String> userIds, @Nullable Instant expiresAt) {
	
	public static final String OPENPGP = "openpgp";
	public static final String COSIGN = "cosign";
	public static final String X509 = "x509";
	private static final Pattern ARMORED = Pattern.compile("-----BEGIN PGP PUBLIC KEY BLOCK-----.*?-----END PGP PUBLIC KEY BLOCK-----", Pattern.DOTALL);
	private static final Pattern PEM = Pattern.compile("-----BEGIN ([A-Z0-9 ]+)-----(.*?)-----END \\1-----", Pattern.DOTALL);
	
	public TrustedKey {
		userIds = List.copyOf(userIds);
	}
	
	/**
	 * Parses every key of a text, an armored OpenPGP keyring with one or more keys, PEM public keys or PEM certificates.<br>
	 *
	 * @throws IllegalArgumentException If the text contains a private key or no key that can be read
	 */
	@NonNull
	public static List<TrustedKey> parse(@NonNull String text) {
		if (text.contains("PRIVATE KEY")) {
			throw new IllegalArgumentException("The text contains a private key, add the public key only");
		}
		List<TrustedKey> keys = new ArrayList<>();
		// Each armored block is read on its own, a decoder stops at the end of the first block of concatenated exports
		Matcher armored = ARMORED.matcher(text);
		while (armored.find()) {
			for (PGPPublicKeyRing ring : OpenPgpVerifier.publicKeys(armored.group())) {
				keys.add(openPgp(ring));
			}
		}
		Matcher matcher = PEM.matcher(text);
		while (matcher.find()) {
			String type = matcher.group(1);
			if (type.startsWith("PGP ")) {
				// An armored OpenPGP block has headers and a checksum, it was read above
				continue;
			}
			byte[] der;
			try {
				der = Base64.getMimeDecoder().decode(matcher.group(2).strip());
			} catch (IllegalArgumentException e) {
				throw new IllegalArgumentException("The " + type + " block is not valid base64");
			}
			switch (type) {
				case "PUBLIC KEY" -> {
					publicKey(der);
					keys.add(new TrustedKey(COSIGN, sha256Hex(der), pem("PUBLIC KEY", der), List.of(), null));
				}
				case "CERTIFICATE" -> {
					X509Certificate certificate = certificate(der);
					keys.add(new TrustedKey(X509, sha256Hex(der), pem("CERTIFICATE", der), List.of(certificate.getSubjectX500Principal().getName()), certificate.getNotAfter().toInstant()));
				}
				default -> {}
			}
		}
		if (keys.isEmpty()) {
			throw new IllegalArgumentException("The text contains no armored OpenPGP public key, PEM public key or PEM certificate");
		}
		return keys;
	}
	
	@NonNull
	private static TrustedKey openPgp(@NonNull PGPPublicKeyRing ring) {
		PGPPublicKey primary = ring.getPublicKey();
		List<String> userIds = new ArrayList<>();
		primary.getUserIDs().forEachRemaining(userIds::add);
		long validSeconds = primary.getValidSeconds();
		Instant expiresAt = validSeconds > 0 ? primary.getCreationTime().toInstant().plusSeconds(validSeconds) : null;
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (ArmoredOutputStream armored = new ArmoredOutputStream(output)) {
			ring.encode(armored, true);
		} catch (IOException e) {
			throw new IllegalArgumentException("The OpenPGP key can not be encoded: " + e.getMessage(), e);
		}
		return new TrustedKey(OPENPGP, openPgpFingerprint(primary), output.toString(StandardCharsets.US_ASCII), userIds, expiresAt);
	}
	
	/**
	 * The fingerprint of an OpenPGP key in upper case hex, as {@code gpg --fingerprint} shows it without spaces.<br>
	 */
	@NonNull
	public static String openPgpFingerprint(@NonNull PGPPublicKey key) {
		return HexFormat.of().withUpperCase().formatHex(key.getFingerprint());
	}
	
	@NonNull
	public static String sha256Hex(byte @NonNull [] data) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException(e);
		}
	}
	
	@NonNull
	private static String pem(@NonNull String type, byte @NonNull [] der) {
		return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der) + "\n-----END " + type + "-----\n";
	}
	
	/**
	 * Reads a public key in its DER encoding (SubjectPublicKeyInfo), an ECDSA, RSA or Ed25519 key as cosign creates them.<br>
	 *
	 * @throws IllegalArgumentException If the key has none of these algorithms
	 */
	@NonNull
	public static PublicKey publicKey(byte @NonNull [] der) {
		for (String algorithm : List.of("EC", "RSA", "Ed25519")) {
			try {
				return KeyFactory.getInstance(algorithm).generatePublic(new X509EncodedKeySpec(der));
			} catch (InvalidKeySpecException | NoSuchAlgorithmException ignored) {}
		}
		throw new IllegalArgumentException("The public key is no ECDSA, RSA or Ed25519 key");
	}
	
	@NonNull
	public static X509Certificate certificate(byte @NonNull [] der) {
		try {
			return (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(der));
		} catch (CertificateException e) {
			throw new IllegalArgumentException("The certificate can not be read: " + e.getMessage(), e);
		}
	}
	
	/**
	 * The DER encoding of the first PEM block of a text.<br>
	 */
	static byte @NonNull [] der(@NonNull String pem) {
		Matcher matcher = PEM.matcher(pem);
		if (!matcher.find()) {
			throw new IllegalArgumentException("Not a PEM text");
		}
		return Base64.getMimeDecoder().decode(matcher.group(2).strip());
	}
}
