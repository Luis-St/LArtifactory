package net.luis.artifactory.repository;

import net.luis.artifactory.signing.SignatureCheck;
import net.luis.artifactory.signing.SignatureStatus;
import net.luis.artifactory.signing.TrustedKey;
import org.bouncycastle.bcpg.sig.IssuerFingerprint;
import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory;
import org.bouncycastle.openpgp.bc.BcPGPPublicKeyRingCollection;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Verifies OpenPGP signatures: the signatures an upstream apt repository signs its {@code Release} with, against the public key configured for the remote repository,
 * and the detached signatures of uploaded artifacts against the keys a repository trusts.<br>
 * <p>
 *     {@code InRelease} is a cleartext signed document (RFC 4880 section 7), {@code Release.gpg} a detached signature of {@code Release}.
 *     The Debian archive signs with several keys at once, a document is valid if one of its signatures was made by a configured key that is not revoked.
 * </p>
 */
public final class OpenPgpVerifier {

	private static final String SIGNED_MESSAGE = "-----BEGIN PGP SIGNED MESSAGE-----";
	private static final String SIGNATURE = "-----BEGIN PGP SIGNATURE-----";

	private OpenPgpVerifier() {}

	/**
	 * Parses an armored public key (or several), as exported with {@code gpg --export --armor} or shipped in a keyring file.<br>
	 *
	 * @throws IllegalArgumentException If the text holds no public key
	 */
	@NonNull
	public static PGPPublicKeyRingCollection publicKeys(@NonNull String armored) {
		try (InputStream input = PGPUtil.getDecoderStream(new ByteArrayInputStream(armored.strip().getBytes(StandardCharsets.US_ASCII)))) {
			PGPPublicKeyRingCollection keys = new BcPGPPublicKeyRingCollection(input);
			if (keys.size() == 0) {
				throw new IllegalArgumentException("The key contains no public key");
			}
			return keys;
		} catch (IOException | PGPException | RuntimeException e) {
			throw e instanceof IllegalArgumentException illegal ? illegal : new IllegalArgumentException("Not an OpenPGP public key: " + e.getMessage(), e);
		}
	}

	/**
	 * Returns the signed text of a cleartext signed document without verifying it, with the dash escaping removed and {@code \n} line endings.<br>
	 *
	 * @throws IllegalArgumentException If the document is not a cleartext signed document
	 */
	@NonNull
	public static String clearSignedText(@NonNull String document) {
		return parse(document).text();
	}

	/**
	 * Verifies a cleartext signed document ({@code InRelease}) and returns its signed text.<br>
	 *
	 * @throws IllegalArgumentException If the document is malformed or no signature of a configured key verifies
	 */
	@NonNull
	public static String verifyClearSigned(@NonNull String document, @NonNull PGPPublicKeyRingCollection keys) {
		ClearSigned parsed = parse(document);
		verify(parsed.signed(), parsed.signature(), keys);
		return parsed.text();
	}

	/**
	 * Verifies a detached armored signature ({@code Release.gpg}) of the data ({@code Release}).<br>
	 *
	 * @throws IllegalArgumentException If no signature of a configured key verifies
	 */
	public static void verifyDetached(byte @NonNull [] data, @NonNull String signature, @NonNull PGPPublicKeyRingCollection keys) {
		verify(data, signature, keys);
	}

	/**
	 * Verifies a detached armored or binary signature of an artifact ({@code .asc}) and describes the result, the content is read as a stream once.<br>
	 * A signature file can hold several signatures, the result is the one of a valid signature if there is one.<br>
	 *
	 * @param keys The trusted keys, null if the repository trusts none
	 */
	public static SignatureCheck.@NonNull Signature verifyArtifact(@NonNull InputStream data, byte @NonNull [] signature, @Nullable PGPPublicKeyRingCollection keys) throws IOException {
		List<PGPSignature> signatures;
		try {
			signatures = signatures(signature);
		} catch (IllegalArgumentException e) {
			return SignatureCheck.Signature.of(TrustedKey.OPENPGP, SignatureStatus.INVALID, null, null, e.getMessage());
		}
		if (signatures.isEmpty()) {
			return SignatureCheck.Signature.of(TrustedKey.OPENPGP, SignatureStatus.INVALID, null, null, "The signature file contains no OpenPGP signature");
		}
		List<SignatureCheck.Signature> results = new ArrayList<>();
		Map<PGPSignature, PGPPublicKeyRing> initialized = new LinkedHashMap<>();
		for (PGPSignature candidate : signatures) {
			PGPPublicKey key = keys == null ? null : keys.getPublicKey(candidate.getKeyID());
			PGPPublicKeyRing ring = keys == null ? null : keys.getPublicKeyRing(candidate.getKeyID());
			if (key == null || ring == null) {
				results.add(SignatureCheck.Signature.of(TrustedKey.OPENPGP, SignatureStatus.UNKNOWN_KEY, issuer(candidate), null, "The signature was made by a key the repository does not trust"));
				continue;
			}
			String fingerprint = TrustedKey.openPgpFingerprint(ring.getPublicKey());
			String signer = firstUserId(ring.getPublicKey());
			String unusable = unusable(ring.getPublicKey(), key, candidate.getCreationTime().toInstant());
			if (unusable != null) {
				results.add(SignatureCheck.Signature.of(TrustedKey.OPENPGP, SignatureStatus.INVALID, fingerprint, signer, unusable));
				continue;
			}
			try {
				candidate.init(new BcPGPContentVerifierBuilderProvider(), key);
				initialized.put(candidate, ring);
			} catch (PGPException e) {
				results.add(SignatureCheck.Signature.of(TrustedKey.OPENPGP, SignatureStatus.INVALID, fingerprint, signer, "The signature can not be verified: " + e.getMessage()));
			}
		}
		if (!initialized.isEmpty()) {
			byte[] buffer = new byte[64 * 1024];
			int read;
			while ((read = data.read(buffer)) >= 0) {
				for (PGPSignature candidate : initialized.keySet()) {
					candidate.update(buffer, 0, read);
				}
			}
			for (Map.Entry<PGPSignature, PGPPublicKeyRing> entry : initialized.entrySet()) {
				String fingerprint = TrustedKey.openPgpFingerprint(entry.getValue().getPublicKey());
				String signer = firstUserId(entry.getValue().getPublicKey());
				boolean valid;
				try {
					valid = entry.getKey().verify();
				} catch (PGPException e) {
					valid = false;
				}
				results.add(valid ? SignatureCheck.Signature.of(TrustedKey.OPENPGP, SignatureStatus.VALID, fingerprint, signer, null)
					: SignatureCheck.Signature.of(TrustedKey.OPENPGP, SignatureStatus.INVALID, fingerprint, signer, "The signature does not match the content"));
			}
		}
		SignatureStatus status = SignatureStatus.combine(results.stream().map(SignatureCheck.Signature::statusValue).toList());
		return results.stream().filter(result -> result.statusValue() == status).findFirst().orElseThrow();
	}
	
	/**
	 * Why a key can not have made a valid signature at the given time, null if it can.<br>
	 */
	@Nullable
	private static String unusable(@NonNull PGPPublicKey primary, @NonNull PGPPublicKey key, java.time.@NonNull Instant signed) {
		if (primary.hasRevocation() || key.hasRevocation()) {
			return "The key that made the signature is revoked";
		}
		for (PGPPublicKey candidate : new PGPPublicKey[] { primary, key }) {
			long validSeconds = candidate.getValidSeconds();
			if (validSeconds > 0 && candidate.getCreationTime().toInstant().plusSeconds(validSeconds).isBefore(signed)) {
				return "The key that made the signature had expired when it signed";
			}
		}
		return null;
	}
	
	@Nullable
	private static String firstUserId(@NonNull PGPPublicKey key) {
		Iterator<String> userIds = key.getUserIDs();
		return userIds.hasNext() ? userIds.next() : null;
	}
	
	/**
	 * The fingerprint of the issuer subpacket, or the key id if the signature names no fingerprint.<br>
	 */
	@NonNull
	private static String issuer(@NonNull PGPSignature signature) {
		if (signature.getHashedSubPackets() != null) {
			IssuerFingerprint fingerprint = signature.getHashedSubPackets().getIssuerFingerprint();
			if (fingerprint != null) {
				return HexFormat.of().withUpperCase().formatHex(fingerprint.getFingerprint());
			}
		}
		return String.format("%016X", signature.getKeyID());
	}
	
	@NonNull
	private static List<PGPSignature> signatures(byte @NonNull [] signature) {
		List<PGPSignature> signatures = new ArrayList<>();
		try (InputStream input = PGPUtil.getDecoderStream(new ByteArrayInputStream(signature))) {
			BcPGPObjectFactory factory = new BcPGPObjectFactory(input);
			Object object;
			while ((object = factory.nextObject()) != null) {
				if (object instanceof PGPSignatureList list) {
					list.forEach(signatures::add);
				}
			}
		} catch (IOException | RuntimeException e) {
			throw new IllegalArgumentException("The signature can not be read: " + e.getMessage(), e);
		}
		return signatures;
	}
	
	private static void verify(byte @NonNull [] data, @NonNull String armored, @NonNull PGPPublicKeyRingCollection keys) {
		List<PGPSignature> signatures = new ArrayList<>();
		try (InputStream input = PGPUtil.getDecoderStream(new ByteArrayInputStream(armored.getBytes(StandardCharsets.US_ASCII)))) {
			BcPGPObjectFactory factory = new BcPGPObjectFactory(input);
			Object object;
			while ((object = factory.nextObject()) != null) {
				if (object instanceof PGPSignatureList list) {
					list.forEach(signatures::add);
				}
			}
		} catch (IOException | RuntimeException e) {
			throw new IllegalArgumentException("The signature can not be read: " + e.getMessage(), e);
		}
		for (PGPSignature signature : signatures) {
			try {
				PGPPublicKey key = keys.getPublicKey(signature.getKeyID());
				if (key == null || key.hasRevocation()) {
					continue;
				}
				signature.init(new BcPGPContentVerifierBuilderProvider(), key);
				signature.update(data);
				if (signature.verify()) {
					return;
				}
			} catch (PGPException ignored) {}
		}
		throw new IllegalArgumentException(signatures.isEmpty() ? "The document has no signature" : "No signature was made by the configured upstream key");
	}

	@NonNull
	private static ClearSigned parse(@NonNull String document) {
		List<String> lines = Arrays.asList(document.replace("\r\n", "\n").split("\n", -1));
		int start = lines.indexOf(SIGNED_MESSAGE);
		if (start < 0) {
			throw new IllegalArgumentException("Not a cleartext signed document");
		}
		// The armor headers (Hash: ...) end with the first empty line
		int text = start + 1;
		while (text < lines.size() && !lines.get(text).isEmpty()) {
			text++;
		}
		int end = lines.indexOf(SIGNATURE);
		if (text >= lines.size() || end <= text) {
			throw new IllegalArgumentException("The cleartext signed document has no signature");
		}
		StringBuilder plain = new StringBuilder();
		ByteArrayOutputStream signed = new ByteArrayOutputStream();
		for (int i = text + 1; i < end; i++) {
			String line = lines.get(i);
			if (line.startsWith("- ")) {
				line = line.substring(2);
			}
			plain.append(line).append('\n');
			// The signature covers the lines without trailing whitespace, separated by CRLF and without the line ending of the last line
			if (i > text + 1) {
				signed.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
			}
			signed.writeBytes(line.replaceAll("[ \\t]+$", "").getBytes(StandardCharsets.UTF_8));
		}
		return new ClearSigned(plain.toString(), signed.toByteArray(), String.join("\n", lines.subList(end, lines.size())));
	}

	/**
	 * A parsed cleartext signed document.<br>
	 *
	 * @param text The signed text with {@code \n} line endings
	 * @param signed The canonical form of the text the signature covers
	 * @param signature The armored signature
	 */
	private record ClearSigned(@NonNull String text, byte @NonNull [] signed, @NonNull String signature) {}
}
