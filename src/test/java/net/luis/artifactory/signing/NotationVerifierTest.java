package net.luis.artifactory.signing;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Map;

import static net.luis.artifactory.signing.TrustedKeyTest.resource;
import static org.junit.jupiter.api.Assertions.*;

class NotationVerifierTest {
	
	private static final String DIGEST = "sha256:6c2a9711b0a9f32b0239d9222eb1072309cf46c6431d319ae249186d811a987c";
	
	private static Map<String, X509Certificate> trust(String resource) throws Exception {
		TrustedKey certificate = TrustedKey.parse(resource(resource)).getFirst();
		return Map.of(certificate.fingerprint(), TrustedKey.certificate(TrustedKey.der(certificate.text())));
	}
	
	@Test
	void verifiesJwsEnvelopes() throws Exception {
		byte[] envelope = resource("notation-chain.jws").getBytes(StandardCharsets.UTF_8);
		Map<String, X509Certificate> trusted = trust("notation-root.crt");
		SignatureCheck.Signature valid = NotationVerifier.jws(envelope, DIGEST, trusted);
		assertEquals(SignatureStatus.VALID, valid.statusValue(), valid.detail());
		assertEquals(trusted.keySet().iterator().next(), valid.keyFingerprint());
		assertTrue(valid.signer().contains("CN=lat-test-leaf"));
		assertEquals(SignatureStatus.UNKNOWN_KEY, NotationVerifier.jws(envelope, DIGEST, Map.of()).statusValue());
		assertEquals(SignatureStatus.INVALID, NotationVerifier.jws(envelope, "sha256:" + "0".repeat(64), trusted).statusValue());
		String tampered = new String(envelope, StandardCharsets.UTF_8).replaceFirst("\"signature\":\"(.)", "\"signature\":\"A");
		assertNotEquals(SignatureStatus.VALID, NotationVerifier.jws(tampered.getBytes(StandardCharsets.UTF_8), DIGEST, trusted).statusValue());
		assertEquals(SignatureStatus.INVALID, NotationVerifier.jws("{}".getBytes(StandardCharsets.UTF_8), DIGEST, trusted).statusValue());
		assertEquals(SignatureStatus.UNVERIFIED, NotationVerifier.unverified(NotationVerifier.COSE).statusValue());
	}
	
	@Test
	void certificatesAreValidNowNotAtTheSigningTime() throws Exception {
		// The certificate was valid on the day of its signing time, the signer chooses that time, so only the current time counts
		SignatureCheck.Signature expired = NotationVerifier.jws(resource("notation.jws").getBytes(StandardCharsets.UTF_8), DIGEST, trust("notation.crt"));
		assertEquals(SignatureStatus.INVALID, expired.statusValue());
		assertTrue(expired.detail().contains("not valid now"), expired.detail());
	}
	
	@Test
	void onlyAuthoritiesSignCertificatesAndOnlyCodeSigningCertificatesSign() throws Exception {
		Map<String, X509Certificate> trusted = trust("notation-root.crt");
		// A leaf of the trusted root that is no certificate authority signed the certificate of the signature
		assertEquals(SignatureStatus.UNKNOWN_KEY, NotationVerifier.jws(resource("notation-non-ca.jws").getBytes(StandardCharsets.UTF_8), DIGEST, trusted).statusValue());
		// A TLS certificate of the trusted root has no code signing usage
		SignatureCheck.Signature tls = NotationVerifier.jws(resource("notation-tls.jws").getBytes(StandardCharsets.UTF_8), DIGEST, trusted);
		assertEquals(SignatureStatus.INVALID, tls.statusValue());
		assertTrue(tls.detail().contains("code signing"), tls.detail());
	}
}
