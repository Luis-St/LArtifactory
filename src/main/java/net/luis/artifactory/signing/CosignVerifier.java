package net.luis.artifactory.signing;

import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.interfaces.ECPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PSSParameterSpec;
import java.util.*;

/**
 * Verifies the signatures cosign attaches to an image against the PEM public keys a repository trusts.<br>
 * <p>
 *     cosign 2 pushes a signature manifest with the tag {@code sha256-<digest>.sig}, each layer is a simple signing payload
 *     ({@code application/vnd.dev.cosign.simplesigning.v1+json}) whose signature is in the annotation {@code dev.cosignproject.cosign/signature}.
 *     The payload names the signed manifest in {@code critical.image.docker-manifest-digest}.
 *     cosign 3 pushes a referrer of the manifest with a Sigstore bundle ({@code application/vnd.dev.sigstore.bundle.v0.3+json}),
 *     a DSSE envelope over an in-toto statement whose subject is the signed manifest.
 *     A signature is only valid if it verifies with a trusted key and names the manifest it is attached to,
 *     a signature copied from another image therefore does not make an image signed.
 * </p>
 */
public final class CosignVerifier {
	
	public static final String FORMAT = "cosign";
	public static final String SIMPLE_SIGNING = "application/vnd.dev.cosign.simplesigning.v1+json";
	public static final String SIGNATURE_ANNOTATION = "dev.cosignproject.cosign/signature";
	public static final String ARTIFACT_TYPE = "application/vnd.dev.cosign.artifact.sig.v1+json";
	/**
	 * The payload type of a DSSE envelope with an in-toto statement, the only type a cosign signature bundle has.<br>
	 */
	private static final String IN_TOTO = "application/vnd.in-toto+json";
	public static final String BUNDLE_PREFIX = "application/vnd.dev.sigstore.bundle";
	public static final String SIGN_PREDICATE = "https://sigstore.dev/cosign/sign/v1";
	private static final String DSSE_PREFIX = "DSSEv1";
	
	private CosignVerifier() {}
	
	/**
	 * The tag cosign 2 pushes the signatures of a manifest to, {@code sha256-<hex>.sig}.<br>
	 */
	@NonNull
	public static String signatureTag(@NonNull String digest) {
		return digest.replace(':', '-') + ".sig";
	}
	
	/**
	 * Verifies a layer of a signature manifest of cosign 2.<br>
	 *
	 * @param payload The content of the layer, the simple signing payload
	 * @param signature The base64 signature of the layer annotation
	 * @param digest The digest of the manifest the signature is attached to
	 * @param keys The trusted public keys by fingerprint
	 */
	public static SignatureCheck.@NonNull Signature simpleSigning(byte @NonNull [] payload, @NonNull String signature, @NonNull String digest, @NonNull Map<String, PublicKey> keys) {
		JsonNode document;
		try {
			document = Json.parse(payload);
		} catch (JacksonException e) {
			return invalid(null, "The signature payload is not valid json");
		}
		String signed = Json.text(document.path("critical").path("image"), "docker-manifest-digest");
		if (!digest.equals(signed)) {
			return invalid(null, "The signature was made for another manifest (" + signed + ")");
		}
		byte[] decoded;
		try {
			decoded = Base64.getDecoder().decode(signature.strip());
		} catch (IllegalArgumentException e) {
			return invalid(null, "The signature is not valid base64");
		}
		return verifyWithKeys(payload, decoded, keys, null);
	}
	
	/**
	 * Verifies a Sigstore bundle of cosign 3.<br>
	 *
	 * @return The result, null if the bundle is no signature, e.g. an attestation that cosign stores in the same way
	 */
	public static SignatureCheck.@Nullable Signature bundle(byte @NonNull [] bundle, @NonNull String digest, @NonNull Map<String, PublicKey> keys) {
		JsonNode document;
		try {
			document = Json.parse(bundle);
		} catch (JacksonException e) {
			return invalid(null, "The Sigstore bundle is not valid json");
		}
		JsonNode envelope = document.path("dsseEnvelope");
		if (!envelope.isObject()) {
			return SignatureCheck.Signature.of(FORMAT, SignatureStatus.UNVERIFIED, null, null, "Sigstore bundles without a DSSE envelope are not verified");
		}
		String payloadType = Json.text(envelope, "payloadType", "");
		// Only an in-toto statement is read as one, an envelope of another type with a statement shaped payload is signed data of another meaning
		if (!IN_TOTO.equals(payloadType)) {
			return invalid(null, "The DSSE envelope has the payload type " + payloadType + ", not " + IN_TOTO);
		}
		byte[] payload;
		try {
			payload = Base64.getDecoder().decode(Json.text(envelope, "payload", ""));
		} catch (IllegalArgumentException e) {
			return invalid(null, "The payload of the DSSE envelope is not valid base64");
		}
		JsonNode statement;
		try {
			statement = Json.parse(payload);
		} catch (JacksonException e) {
			return invalid(null, "The payload of the DSSE envelope is not valid json");
		}
		if (!SIGN_PREDICATE.equals(Json.text(statement, "predicateType"))) {
			return null;
		}
		boolean names = false;
		for (JsonNode subject : statement.path("subject")) {
			names |= digest.equals("sha256:" + Json.text(subject.path("digest"), "sha256", ""));
		}
		if (!names) {
			return invalid(null, "The signature was made for another manifest");
		}
		byte[] signed = pae(payloadType, payload);
		String hint = Json.text(document.path("verificationMaterial").path("publicKey"), "hint");
		String preferred = null;
		if (hint != null) {
			try {
				preferred = HexFormat.of().formatHex(Base64.getDecoder().decode(hint));
			} catch (IllegalArgumentException ignored) {}
		}
		SignatureCheck.Signature best = null;
		for (JsonNode entry : envelope.path("signatures")) {
			byte[] signature;
			try {
				signature = Base64.getDecoder().decode(Json.text(entry, "sig", ""));
			} catch (IllegalArgumentException e) {
				continue;
			}
			SignatureCheck.Signature result = verifyWithKeys(signed, signature, keys, preferred);
			if (result.statusValue() == SignatureStatus.VALID) {
				return result;
			}
			best = best == null ? result : best;
		}
		if (best == null) {
			return invalid(null, "The DSSE envelope contains no signature");
		}
		if (document.path("verificationMaterial").has("certificate") || document.path("verificationMaterial").has("x509CertificateChain")) {
			return SignatureCheck.Signature.of(FORMAT, SignatureStatus.UNKNOWN_KEY, null, null, "Keyless signatures with a Fulcio certificate are not verified, only trusted public keys");
		}
		return best;
	}
	
	/**
	 * The pre-authentication encoding of DSSE that the signature of an envelope covers.<br>
	 */
	static byte @NonNull [] pae(@NonNull String payloadType, byte @NonNull [] payload) {
		byte[] type = payloadType.getBytes(StandardCharsets.UTF_8);
		byte[] header = (DSSE_PREFIX + " " + type.length + " " + payloadType + " " + payload.length + " ").getBytes(StandardCharsets.UTF_8);
		byte[] result = Arrays.copyOf(header, header.length + payload.length);
		System.arraycopy(payload, 0, result, header.length, payload.length);
		return result;
	}
	
	private static SignatureCheck.@NonNull Signature verifyWithKeys(byte @NonNull [] data, byte @NonNull [] signature, @NonNull Map<String, PublicKey> keys, @Nullable String preferred) {
		List<Map.Entry<String, PublicKey>> ordered = new ArrayList<>(keys.entrySet());
		ordered.sort(Comparator.comparing(entry -> !entry.getKey().equals(preferred)));
		for (Map.Entry<String, PublicKey> key : ordered) {
			if (verify(key.getValue(), data, signature)) {
				return SignatureCheck.Signature.of(FORMAT, SignatureStatus.VALID, key.getKey(), null, null);
			}
		}
		return SignatureCheck.Signature.of(FORMAT, SignatureStatus.UNKNOWN_KEY, preferred == null || keys.containsKey(preferred) ? null : preferred, null,
			keys.isEmpty() ? "The repository trusts no cosign public key" : "No trusted public key verifies the signature");
	}
	
	/**
	 * Verifies a signature with the algorithm cosign uses for the key: ECDSA with the hash of the curve size, RSA with PKCS #1 or PSS and SHA-256, or Ed25519.<br>
	 */
	public static boolean verify(@NonNull PublicKey key, byte @NonNull [] data, byte @NonNull [] signature) {
		List<String> algorithms = switch (key.getAlgorithm()) {
			case "EC" -> {
				int size = key instanceof ECPublicKey ec ? ec.getParams().getCurve().getField().getFieldSize() : 256;
				yield List.of(size > 384 ? "SHA512withECDSA" : size > 256 ? "SHA384withECDSA" : "SHA256withECDSA");
			}
			case "RSA" -> List.of("SHA256withRSA", "RSASSA-PSS");
			default -> List.of("Ed25519");
		};
		for (String algorithm : algorithms) {
			try {
				java.security.Signature verifier = java.security.Signature.getInstance(algorithm);
				if ("RSASSA-PSS".equals(algorithm)) {
					verifier.setParameter(new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1));
				}
				verifier.initVerify(key);
				verifier.update(data);
				if (verifier.verify(signature)) {
					return true;
				}
			} catch (GeneralSecurityException | RuntimeException ignored) {}
		}
		return false;
	}
	
	private static SignatureCheck.@NonNull Signature invalid(@Nullable String fingerprint, @NonNull String detail) {
		return SignatureCheck.Signature.of(FORMAT, SignatureStatus.INVALID, fingerprint, null, detail);
	}
}
