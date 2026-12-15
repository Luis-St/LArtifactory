package net.luis.artifactory.signing;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.Map;

import static net.luis.artifactory.signing.TrustedKeyTest.resource;
import static org.junit.jupiter.api.Assertions.*;

class CosignVerifierTest {
	
	private static final String V2_DIGEST = "sha256:6c2a9711b0a9f32b0239d9222eb1072309cf46c6431d319ae249186d811a987c";
	private static final String V3_DIGEST = "sha256:6a645d7ebeb0b1771e0e7a828bc4e83e36a24756b0dc0bd102499a0094e2a21c";
	
	private static KeyPair keyPair() throws GeneralSecurityException {
		KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp256r1"));
		return generator.generateKeyPair();
	}
	
	private static String sign(KeyPair pair, byte[] payload) throws GeneralSecurityException {
		Signature signature = Signature.getInstance("SHA256withECDSA");
		signature.initSign(pair.getPrivate());
		signature.update(payload);
		return Base64.getEncoder().encodeToString(signature.sign());
	}
	
	private static Map<String, PublicKey> trust(KeyPair pair) {
		return Map.of(TrustedKey.sha256Hex(pair.getPublic().getEncoded()), pair.getPublic());
	}
	
	@Test
	void verifiesSimpleSigningPayloads() throws Exception {
		KeyPair pair = keyPair();
		byte[] payload = resource("v2-payload.json").getBytes(StandardCharsets.UTF_8);
		String signature = sign(pair, payload);
		SignatureCheck.Signature valid = CosignVerifier.simpleSigning(payload, signature, V2_DIGEST, trust(pair));
		assertEquals(SignatureStatus.VALID, valid.statusValue());
		assertEquals(TrustedKey.sha256Hex(pair.getPublic().getEncoded()), valid.keyFingerprint());
		assertEquals(SignatureStatus.INVALID, CosignVerifier.simpleSigning(payload, signature, "sha256:" + "0".repeat(64), trust(pair)).statusValue(),
			"a signature copied from another image names another manifest");
		assertEquals(SignatureStatus.UNKNOWN_KEY, CosignVerifier.simpleSigning(payload, signature, V2_DIGEST, trust(keyPair())).statusValue());
		assertEquals(SignatureStatus.UNKNOWN_KEY, CosignVerifier.simpleSigning(payload, signature, V2_DIGEST, Map.of()).statusValue());
		byte[] changed = new String(payload, StandardCharsets.UTF_8).replace("localhost:5000/demo", "localhost:5000/evil").getBytes(StandardCharsets.UTF_8);
		assertNotEquals(SignatureStatus.VALID, CosignVerifier.simpleSigning(changed, signature, V2_DIGEST, trust(pair)).statusValue(), "a changed payload");
		assertEquals(SignatureStatus.INVALID, CosignVerifier.simpleSigning(payload, "not base64!", V2_DIGEST, trust(pair)).statusValue());
	}
	
	@Test
	void verifiesSigstoreBundlesOfCosign3() throws Exception {
		byte[] bundle = resource("v3-bundle.json").getBytes(StandardCharsets.UTF_8);
		TrustedKey key = TrustedKey.parse(resource("cosign.pub")).getFirst();
		Map<String, PublicKey> keys = Map.of(key.fingerprint(), TrustedKey.publicKey(TrustedKey.der(key.text())));
		SignatureCheck.Signature valid = CosignVerifier.bundle(bundle, V3_DIGEST, keys);
		assertNotNull(valid);
		assertEquals(SignatureStatus.VALID, valid.statusValue(), "the bundle was created with cosign 3");
		assertEquals(key.fingerprint(), valid.keyFingerprint());
		assertEquals(SignatureStatus.INVALID, CosignVerifier.bundle(bundle, V2_DIGEST, keys).statusValue());
		assertEquals(SignatureStatus.UNKNOWN_KEY, CosignVerifier.bundle(bundle, V3_DIGEST, trust(keyPair())).statusValue());
		// An envelope of another payload type is not read as a statement, even if its payload looks like one
		byte[] otherType = new String(bundle, StandardCharsets.UTF_8).replace("application/vnd.in-toto+json", "application/vnd.example+json").getBytes(StandardCharsets.UTF_8);
		SignatureCheck.Signature refused = CosignVerifier.bundle(otherType, V3_DIGEST, keys);
		assertNotNull(refused);
		assertEquals(SignatureStatus.INVALID, refused.statusValue());
	}
}
