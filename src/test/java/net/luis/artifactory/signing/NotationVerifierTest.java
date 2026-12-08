package net.luis.artifactory.signing;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Map;

import static net.luis.artifactory.signing.TrustedKeyTest.resource;
import static org.junit.jupiter.api.Assertions.*;

class NotationVerifierTest {
	
	private static final String DIGEST = "sha256:6c2a9711b0a9f32b0239d9222eb1072309cf46c6431d319ae249186d811a987c";
	
	@Test
	void verifiesJwsEnvelopes() throws Exception {
		byte[] envelope = resource("notation.jws").getBytes(StandardCharsets.UTF_8);
		TrustedKey certificate = TrustedKey.parse(resource("notation.crt")).getFirst();
		Map<String, X509Certificate> trusted = Map.of(certificate.fingerprint(), TrustedKey.certificate(TrustedKey.der(certificate.text())));
		SignatureCheck.Signature valid = NotationVerifier.jws(envelope, DIGEST, trusted);
		assertEquals(SignatureStatus.VALID, valid.statusValue(), valid.detail());
		assertEquals(certificate.fingerprint(), valid.keyFingerprint());
		assertTrue(valid.signer().contains("CN=lat-test"));
		assertEquals(SignatureStatus.UNKNOWN_KEY, NotationVerifier.jws(envelope, DIGEST, Map.of()).statusValue());
		assertEquals(SignatureStatus.INVALID, NotationVerifier.jws(envelope, "sha256:" + "0".repeat(64), trusted).statusValue());
		String tampered = new String(envelope, StandardCharsets.UTF_8).replaceFirst("\"signature\":\"(.)", "\"signature\":\"A");
		assertNotEquals(SignatureStatus.VALID, NotationVerifier.jws(tampered.getBytes(StandardCharsets.UTF_8), DIGEST, trusted).statusValue());
		assertEquals(SignatureStatus.INVALID, NotationVerifier.jws("{}".getBytes(StandardCharsets.UTF_8), DIGEST, trusted).statusValue());
		assertEquals(SignatureStatus.UNVERIFIED, NotationVerifier.unverified(NotationVerifier.COSE).statusValue());
	}
}
