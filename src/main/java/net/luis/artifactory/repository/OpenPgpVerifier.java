package net.luis.artifactory.repository;

import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory;
import org.bouncycastle.openpgp.bc.BcPGPPublicKeyRingCollection;
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider;
import org.jspecify.annotations.NonNull;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Verifies the OpenPGP signatures an upstream apt repository signs its {@code Release} with, against the public key configured for the remote repository.<br>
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
