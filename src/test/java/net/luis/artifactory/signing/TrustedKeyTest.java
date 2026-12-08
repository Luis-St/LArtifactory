package net.luis.artifactory.signing;

import net.luis.artifactory.repository.SigningKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;

class TrustedKeyTest {
	
	static String resource(String name) throws IOException {
		try (InputStream input = Objects.requireNonNull(TrustedKeyTest.class.getResourceAsStream("/signatures/" + name), name)) {
			return new String(input.readAllBytes(), StandardCharsets.UTF_8);
		}
	}
	
	@Test
	void parsesOpenPgpKeys(@TempDir Path storage) {
		SigningKey first = SigningKey.load(SigningKey.Purpose.MAVEN, null, null, storage.resolve("a"));
		SigningKey second = SigningKey.load(SigningKey.Purpose.DEBIAN, null, null, storage.resolve("b"));
		List<TrustedKey> keys = TrustedKey.parse(first.armoredPublicKey() + "\n" + second.armoredPublicKey());
		assertEquals(2, keys.size(), "several armored keys are read at once");
		assertEquals(TrustedKey.OPENPGP, keys.getFirst().kind());
		assertEquals(first.fingerprint(), keys.getFirst().fingerprint());
		assertEquals(List.of("LArtifactory Maven artifact signing key"), keys.getFirst().userIds());
		assertNull(keys.getFirst().expiresAt(), "a generated key does not expire");
		assertEquals(keys.getFirst().fingerprint(), TrustedKey.parse(keys.getFirst().text()).getFirst().fingerprint(), "the stored text is the key itself");
	}
	
	@Test
	void parsesPemKeysAndCertificates() throws IOException {
		TrustedKey cosign = TrustedKey.parse(resource("cosign.pub")).getFirst();
		assertEquals(TrustedKey.COSIGN, cosign.kind());
		assertEquals(64, cosign.fingerprint().length());
		assertEquals("EC", TrustedKey.publicKey(TrustedKey.der(cosign.text())).getAlgorithm());
		TrustedKey certificate = TrustedKey.parse(resource("notation.crt")).getFirst();
		assertEquals(TrustedKey.X509, certificate.kind());
		assertEquals(Instant.parse("2026-11-30T00:00:00Z"), certificate.expiresAt());
		assertTrue(certificate.userIds().getFirst().contains("CN=lat-test"));
		assertEquals(2, TrustedKey.parse(resource("cosign.pub") + resource("notation.crt")).size());
	}
	
	@Test
	void rejectsPrivateKeysAndGarbage() {
		assertThrows(IllegalArgumentException.class, () -> TrustedKey.parse("-----BEGIN PRIVATE KEY-----\nMIIB\n-----END PRIVATE KEY-----\n"));
		assertThrows(IllegalArgumentException.class, () -> TrustedKey.parse("-----BEGIN PGP PRIVATE KEY BLOCK-----\n\nabc\n-----END PGP PRIVATE KEY BLOCK-----\n"));
		assertThrows(IllegalArgumentException.class, () -> TrustedKey.parse("not a key"));
		assertThrows(IllegalArgumentException.class, () -> TrustedKey.parse("-----BEGIN PUBLIC KEY-----\nAAAA\n-----END PUBLIC KEY-----\n"), "a block that is no key");
	}
	
	@Test
	void combinesStatuses() {
		assertEquals(SignatureStatus.VALID, SignatureStatus.combine(List.of(SignatureStatus.INVALID, SignatureStatus.VALID)), "one valid signature is enough");
		assertEquals(SignatureStatus.INVALID, SignatureStatus.combine(List.of(SignatureStatus.UNKNOWN_KEY, SignatureStatus.INVALID)));
		assertEquals(SignatureStatus.UNKNOWN_KEY, SignatureStatus.combine(List.of(SignatureStatus.UNVERIFIED, SignatureStatus.UNKNOWN_KEY)));
		assertEquals(SignatureStatus.UNSIGNED, SignatureStatus.combine(List.of()));
		assertEquals(SignatureStatus.UNSIGNED, SignatureCheck.of(List.of()).statusValue());
	}
}
