package net.luis.artifactory.repository;

import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class OpenPgpVerifierTest {
	
	@Test
	void verifiesClearSignedAndDetachedSignatures(@TempDir Path storage) {
		SigningKey key = SigningKey.load(SigningKey.Purpose.DEBIAN, null, null, storage);
		PGPPublicKeyRingCollection keys = OpenPgpVerifier.publicKeys(key.armoredPublicKey());
		String text = "Origin: test\nSuite: stable\n-dash line\n";
		String clearSigned = key.clearSign(text, Instant.now());
		assertTrue(clearSigned.contains("\n- -dash line\n"), "a line starting with a dash is escaped");
		assertEquals(text, OpenPgpVerifier.verifyClearSigned(clearSigned, keys), "the escaping is removed");
		assertEquals(text, OpenPgpVerifier.clearSignedText(clearSigned.replace("\n", "\r\n")), "line endings of the document do not matter");
		byte[] data = text.getBytes(StandardCharsets.UTF_8);
		OpenPgpVerifier.verifyDetached(data, key.detachedSignature(data, Instant.now()), keys);
	}
	
	@Test
	void rejectsChangedDocumentsAndOtherKeys(@TempDir Path storage) {
		SigningKey key = SigningKey.load(SigningKey.Purpose.DEBIAN, null, null, storage.resolve("a"));
		SigningKey other = SigningKey.load(SigningKey.Purpose.DEBIAN, null, null, storage.resolve("b"));
		PGPPublicKeyRingCollection keys = OpenPgpVerifier.publicKeys(key.armoredPublicKey());
		String clearSigned = key.clearSign("Origin: test\n", Instant.now());
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.verifyClearSigned(clearSigned.replace("Origin: test", "Origin: evil"), keys));
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.verifyClearSigned(other.clearSign("Origin: test\n", Instant.now()), keys), "a signature of another key");
		byte[] data = "Origin: test\n".getBytes(StandardCharsets.UTF_8);
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.verifyDetached("Origin: evil\n".getBytes(StandardCharsets.UTF_8), key.detachedSignature(data, Instant.now()), keys));
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.clearSignedText("Origin: test\n"), "a document without signature");
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.publicKeys("not a key"));
	}
	
	@Test
	void verifiesDetachedSignaturesOfArtifacts(@TempDir Path storage) throws Exception {
		SigningKey key = SigningKey.load(SigningKey.Purpose.MAVEN, null, null, storage.resolve("a"));
		SigningKey other = SigningKey.load(SigningKey.Purpose.MAVEN, null, null, storage.resolve("b"));
		PGPPublicKeyRingCollection keys = OpenPgpVerifier.publicKeys(key.armoredPublicKey());
		byte[] artifact = "artifact content".getBytes(StandardCharsets.UTF_8);
		byte[] signature = key.detachedSignature(new java.io.ByteArrayInputStream(artifact), Instant.now()).getBytes(StandardCharsets.US_ASCII);
		var valid = OpenPgpVerifier.verifyArtifact(new java.io.ByteArrayInputStream(artifact), signature, keys);
		assertEquals(net.luis.artifactory.signing.SignatureStatus.VALID, valid.statusValue());
		assertEquals(key.fingerprint(), valid.keyFingerprint());
		assertEquals("LArtifactory Maven artifact signing key", valid.signer());
		assertEquals(net.luis.artifactory.signing.SignatureStatus.INVALID, OpenPgpVerifier.verifyArtifact(new java.io.ByteArrayInputStream("changed".getBytes(StandardCharsets.UTF_8)), signature, keys).statusValue());
		var unknown = OpenPgpVerifier.verifyArtifact(new java.io.ByteArrayInputStream(artifact), other.detachedSignature(artifact, Instant.now()).getBytes(StandardCharsets.US_ASCII), keys);
		assertEquals(net.luis.artifactory.signing.SignatureStatus.UNKNOWN_KEY, unknown.statusValue());
		assertEquals(other.signingFingerprint(), unknown.keyFingerprint(), "the issuer fingerprint of the signature names the unknown key");
		assertEquals(net.luis.artifactory.signing.SignatureStatus.UNKNOWN_KEY, OpenPgpVerifier.verifyArtifact(new java.io.ByteArrayInputStream(artifact), signature, null).statusValue());
		assertEquals(net.luis.artifactory.signing.SignatureStatus.INVALID, OpenPgpVerifier.verifyArtifact(new java.io.ByteArrayInputStream(artifact), "garbage".getBytes(StandardCharsets.US_ASCII), keys).statusValue());
	}
}
