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
		DebianSigningKey key = DebianSigningKey.load(null, null, storage);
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
		DebianSigningKey key = DebianSigningKey.load(null, null, storage.resolve("a"));
		DebianSigningKey other = DebianSigningKey.load(null, null, storage.resolve("b"));
		PGPPublicKeyRingCollection keys = OpenPgpVerifier.publicKeys(key.armoredPublicKey());
		String clearSigned = key.clearSign("Origin: test\n", Instant.now());
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.verifyClearSigned(clearSigned.replace("Origin: test", "Origin: evil"), keys));
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.verifyClearSigned(other.clearSign("Origin: test\n", Instant.now()), keys), "a signature of another key");
		byte[] data = "Origin: test\n".getBytes(StandardCharsets.UTF_8);
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.verifyDetached("Origin: evil\n".getBytes(StandardCharsets.UTF_8), key.detachedSignature(data, Instant.now()), keys));
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.clearSignedText("Origin: test\n"), "a document without signature");
		assertThrows(IllegalArgumentException.class, () -> OpenPgpVerifier.publicKeys("not a key"));
	}
}
