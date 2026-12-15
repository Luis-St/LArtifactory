package net.luis.artifactory.signing;

import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.cert.X509Certificate;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.*;

/**
 * Verifies the JWS envelopes of Notation signatures against the certificates a repository trusts.<br>
 * <p>
 *     A Notation signature is a referrer of the signed manifest with the artifact type {@code application/vnd.cncf.notary.signature},
 *     its layer is a JWS ({@code application/jose+json}) or a COSE ({@code application/cose}) envelope.
 *     The JWS carries the certificate chain of the signing key in {@code x5c}, it is valid if the chain leads to a trusted certificate,
 *     the leaf certificate was valid at the signing time, the signature verifies with the leaf key and the payload names the signed manifest.
 *     COSE envelopes are detected but not verified, they need a CBOR parser.
 *     The trust policy of Notation (registry scopes, trusted identities, revocation checks) is not evaluated, a trusted certificate trusts every signature it anchors.
 * </p>
 */
public final class NotationVerifier {
	
	/**
	 * The object identifier of the extended key usage code signing.<br>
	 */
	private static final String CODE_SIGNING = "1.3.6.1.5.5.7.3.3";
	
	public static final String FORMAT = "notation";
	public static final String ARTIFACT_TYPE = "application/vnd.cncf.notary.signature";
	public static final String JWS = "application/jose+json";
	public static final String COSE = "application/cose";
	private static final String PAYLOAD_TYPE = "application/vnd.cncf.notary.payload.v1+json";
	private static final Set<String> KNOWN_CRITICAL = Set.of("io.cncf.notary.signingScheme", "io.cncf.notary.expiry", "io.cncf.notary.authenticSigningTime", "io.cncf.notary.verificationPlugin",
		"io.cncf.notary.verificationPluginMinVersion");
	
	private NotationVerifier() {}
	
	/**
	 * The result of a signature in an envelope that is not verified, a COSE envelope.<br>
	 */
	public static SignatureCheck.@NonNull Signature unverified(@NonNull String mediaType) {
		return SignatureCheck.Signature.of(FORMAT, SignatureStatus.UNVERIFIED, null, null, "Signed with Notation, " + mediaType + " envelopes are not verified");
	}
	
	/**
	 * Verifies a JWS envelope of Notation.<br>
	 *
	 * @param envelope The content of the layer of the signature manifest
	 * @param digest The digest of the manifest the signature refers to
	 * @param trusted The trusted certificates by fingerprint
	 */
	public static SignatureCheck.@NonNull Signature jws(byte @NonNull [] envelope, @NonNull String digest, @NonNull Map<String, X509Certificate> trusted) {
		JsonNode document;
		JsonNode header;
		JsonNode payload;
		byte[] signature;
		try {
			document = Json.parse(envelope);
			header = Json.parse(decodeUrl(Json.text(document, "protected", "")));
			payload = Json.parse(decodeUrl(Json.text(document, "payload", "")));
			signature = decodeUrl(Json.text(document, "signature", ""));
		} catch (JacksonException | IllegalArgumentException e) {
			return invalid(null, null, "The JWS envelope can not be read");
		}
		if (!PAYLOAD_TYPE.equals(Json.text(header, "cty"))) {
			return invalid(null, null, "The JWS envelope has no Notation payload");
		}
		for (JsonNode critical : header.path("crit")) {
			if (!KNOWN_CRITICAL.contains(critical.asString(""))) {
				return SignatureCheck.Signature.of(FORMAT, SignatureStatus.UNVERIFIED, null, null, "The signature has the unknown critical header " + critical.asString(""));
			}
		}
		if (header.has("io.cncf.notary.verificationPlugin")) {
			return SignatureCheck.Signature.of(FORMAT, SignatureStatus.UNVERIFIED, null, null, "The signature needs the verification plugin " + Json.text(header, "io.cncf.notary.verificationPlugin"));
		}
		List<X509Certificate> chain = new ArrayList<>();
		try {
			for (JsonNode certificate : document.path("header").path("x5c")) {
				chain.add(TrustedKey.certificate(Base64.getDecoder().decode(certificate.asString(""))));
			}
		} catch (IllegalArgumentException e) {
			return invalid(null, null, "The certificate chain of the signature can not be read");
		}
		if (chain.isEmpty()) {
			return invalid(null, null, "The signature has no certificate chain");
		}
		X509Certificate leaf = chain.getFirst();
		String signer = leaf.getSubjectX500Principal().getName();
		String target = Json.text(payload.path("targetArtifact"), "digest");
		if (!digest.equals(target)) {
			return invalid(null, signer, "The signature was made for another manifest (" + target + ")");
		}
		try {
			OffsetDateTime.parse(Json.text(header, "io.cncf.notary.signingTime", ""));
		} catch (DateTimeParseException e) {
			return invalid(null, signer, "The signature has no valid signing time");
		}
		String expiry = Json.text(header, "io.cncf.notary.expiry");
		if (expiry != null) {
			try {
				if (OffsetDateTime.parse(expiry).toInstant().isBefore(Instant.now())) {
					return invalid(null, signer, "The signature expired at " + expiry);
				}
			} catch (DateTimeParseException e) {
				return invalid(null, signer, "The signature has an invalid expiry");
			}
		}
		String anchor = anchor(chain, trusted);
		if (anchor == null) {
			return SignatureCheck.Signature.of(FORMAT, SignatureStatus.UNKNOWN_KEY, TrustedKey.sha256Hex(encoded(chain.getLast())), signer,
				trusted.isEmpty() ? "The repository trusts no certificate" : "The certificate chain does not lead to a trusted certificate");
		}
		// The signing time is chosen by the signer, the Notary Project only trusts it with a timestamp countersignature, which is not verified here,
		// so the certificates have to be valid now, an expired or revoked certificate could sign with a time of last year otherwise
		Instant now = Instant.now();
		for (X509Certificate certificate : chain) {
			try {
				certificate.checkValidity(Date.from(now));
			} catch (GeneralSecurityException e) {
				return invalid(anchor, signer, "A certificate of the chain is not valid now (" + now + "), signatures are checked against the current time without a timestamp");
			}
		}
		if (!isCodeSigning(leaf)) {
			return invalid(anchor, signer, "The signing certificate is no code signing certificate, it needs the key usage digitalSignature and the extended key usage codeSigning");
		}
		byte[] input = (Json.text(document, "protected", "") + "." + Json.text(document, "payload", "")).getBytes(StandardCharsets.US_ASCII);
		if (!verify(Json.text(header, "alg", ""), leaf, input, signature)) {
			return invalid(anchor, signer, "The signature does not match the envelope");
		}
		return SignatureCheck.Signature.of(FORMAT, SignatureStatus.VALID, anchor, signer, null);
	}
	
	/**
	 * Checks that every certificate of the chain is signed by the next and returns the fingerprint of the trusted certificate the chain leads to.<br>
	 *
	 * @return The fingerprint, null if the chain is broken or leads to no trusted certificate
	 */
	@Nullable
	private static String anchor(@NonNull List<X509Certificate> chain, @NonNull Map<String, X509Certificate> trusted) {
		for (int i = 0; i < chain.size(); i++) {
			X509Certificate certificate = chain.get(i);
			String fingerprint = TrustedKey.sha256Hex(encoded(certificate));
			if (trusted.containsKey(fingerprint)) {
				return fingerprint;
			}
			if (i + 1 < chain.size()) {
				// Only a certificate authority may sign a certificate, any leaf of a trusted authority could issue certificates of its own otherwise
				if (!isAuthority(chain.get(i + 1)) || !signedBy(certificate, chain.get(i + 1))) {
					return null;
				}
				continue;
			}
			// The chain may end below the trusted root, which then signed its last certificate
			for (Map.Entry<String, X509Certificate> root : trusted.entrySet()) {
				if (root.getValue().getSubjectX500Principal().equals(certificate.getIssuerX500Principal()) && isAuthority(root.getValue()) && signedBy(certificate, root.getValue())) {
					return root.getKey();
				}
			}
		}
		return null;
	}
	
	/**
	 * Whether a certificate may sign certificates: it is a certificate authority ({@code cA=true}) with the key usage {@code keyCertSign}.<br>
	 */
	private static boolean isAuthority(@NonNull X509Certificate certificate) {
		boolean[] usage = certificate.getKeyUsage();
		return certificate.getBasicConstraints() >= 0 && usage != null && usage.length > 5 && usage[5];
	}
	
	/**
	 * Whether a certificate may sign artifacts: the key usage {@code digitalSignature} and the extended key usage {@code codeSigning}, as the Notary Project requires.<br>
	 */
	private static boolean isCodeSigning(@NonNull X509Certificate certificate) {
		boolean[] usage = certificate.getKeyUsage();
		try {
			List<String> extended = certificate.getExtendedKeyUsage();
			return usage != null && usage.length > 0 && usage[0] && extended != null && extended.contains(CODE_SIGNING);
		} catch (GeneralSecurityException e) {
			return false;
		}
	}
	
	private static boolean signedBy(@NonNull X509Certificate certificate, @NonNull X509Certificate issuer) {
		try {
			certificate.verify(issuer.getPublicKey());
			return true;
		} catch (GeneralSecurityException e) {
			return false;
		}
	}
	
	private static byte @NonNull [] encoded(@NonNull X509Certificate certificate) {
		try {
			return certificate.getEncoded();
		} catch (GeneralSecurityException e) {
			throw new IllegalStateException(e);
		}
	}
	
	/**
	 * Verifies the JWS signature with the algorithms Notation signs with, RSASSA-PSS and ECDSA with SHA-256, SHA-384 or SHA-512.<br>
	 */
	private static boolean verify(@NonNull String algorithm, @NonNull X509Certificate leaf, byte @NonNull [] input, byte @NonNull [] signature) {
		try {
			java.security.Signature verifier;
			switch (algorithm) {
				case "PS256", "PS384", "PS512" -> {
					String hash = "SHA-" + algorithm.substring(2);
					verifier = java.security.Signature.getInstance("RSASSA-PSS");
					verifier.setParameter(new PSSParameterSpec(hash, "MGF1", new MGF1ParameterSpec(hash), Integer.parseInt(algorithm.substring(2)) / 8, 1));
				}
				case "ES256", "ES384", "ES512" -> verifier = java.security.Signature.getInstance("SHA" + algorithm.substring(2) + "withECDSAinP1363Format");
				default -> {
					return false;
				}
			}
			verifier.initVerify(leaf.getPublicKey());
			verifier.update(input);
			return verifier.verify(signature);
		} catch (GeneralSecurityException | RuntimeException e) {
			return false;
		}
	}
	
	private static byte @NonNull [] decodeUrl(@NonNull String value) {
		return Base64.getUrlDecoder().decode(value);
	}
	
	private static SignatureCheck.@NonNull Signature invalid(@Nullable String fingerprint, @Nullable String signer, @NonNull String detail) {
		return SignatureCheck.Signature.of(FORMAT, SignatureStatus.INVALID, fingerprint, signer, detail);
	}
}
