package net.luis.artifactory;

import net.luis.artifactory.config.*;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.repository.OpenPgpVerifier;
import net.luis.artifactory.repository.SigningKey;
import net.luis.artifactory.signing.SignatureStatus;
import net.luis.artifactory.util.Json;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.*;
import java.security.spec.ECGenParameterSpec;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the signatures the server makes for Maven artifacts, the verification of uploaded signatures of Maven, PyPI and OCI with the policies of repositories
 * and the trusted keys against a server with a PostgreSQL container, skipped if docker is not available.<br>
 * <p>
 *     The OpenPGP keys of the uploaders are generated like the keys of the server, the cosign signatures are made with a generated ECDSA P-256 key
 *     in the layout cosign 2 pushes them.
 * </p>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SignatureIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";
	private static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";
	private static final String INDEX_TYPE = "application/vnd.oci.image.index.v1+json";
	private static final String JAR = "net/example/lib/1.0.0/lib-1.0.0.jar";

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path storage;
	@TempDir
	static Path keys;

	private final HttpClient client = HttpClient.newHttpClient();
	private Application.Server server;
	private String base;
	private String admin;
	private String reader;
	private SigningKey alice;
	private SigningKey mallory;
	private KeyPair cosign;

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private static byte[] utf8(String value) {
		return value.getBytes(StandardCharsets.UTF_8);
	}

	private static String sha256(byte[] data) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
	}

	private static String hex(String algorithm, byte[] data) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(data));
	}

	private static String query(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private static byte[] sign(SigningKey key, byte[] data) {
		return utf8(key.detachedSignature(data, Instant.now()));
	}

	private static String json(String value) {
		return Json.write(Json.MAPPER.getNodeFactory().textNode(value));
	}

	@BeforeAll
	void start() throws Exception {
		int port;
		try (ServerSocket socket = new ServerSocket(0)) {
			port = socket.getLocalPort();
		}
		ServerConfig config = ServerConfig.from(Env.of(Map.of(
			EnvKeys.PORT, String.valueOf(port),
			EnvKeys.STORAGE_PATH, storage.toString(),
			EnvKeys.ADMIN_PASSWORD, ADMIN_PASSWORD,
			EnvKeys.REMOTE_METADATA_TTL, "0"
		)));
		this.server = Application.start(config, new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), MailSender.disabled());
		this.base = "http://localhost:" + this.server.port();
		this.admin = basic("admin", ADMIN_PASSWORD);
		this.reader = basic("reader", "reader-password-123");
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"reader\",\"password\":\"reader-password-123\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"*\",\"username\":\"reader\",\"level\":\"READ\"}");
		this.alice = SigningKey.load(SigningKey.Purpose.MAVEN, null, null, keys.resolve("alice"));
		this.mallory = SigningKey.load(SigningKey.Purpose.MAVEN, null, null, keys.resolve("mallory"));
		KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp256r1"));
		this.cosign = generator.generateKeyPair();
	}

	@AfterAll
	void stop() {
		if (this.server != null) {
			this.server.stop();
		}
	}

	private void repository(String body) throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, body);
	}

	private void settings(String repository, String body) throws Exception {
		this.expect(200, "PATCH", TestRepositories.path(this.client, this.base, this.admin, repository) + "/settings", this.admin, body);
	}

	private JsonNode trust(String repository, String key) throws Exception {
		return Json.parse(this.expect(201, "POST", TestRepositories.path(this.client, this.base, this.admin, repository) + "/trusted-keys", this.admin, "{\"key\":" + json(key) + "}").body());
	}

	private JsonNode signatures(String repository, String packageName, String version) throws Exception {
		return Json.parse(this.expect(200, "GET", TestRepositories.path(this.client, this.base, this.admin, repository) + "/signatures?package=" + query(packageName) + "&version=" + query(version), this.admin, null).body());
	}

	private static JsonNode file(JsonNode signatures, String path) {
		for (JsonNode file : signatures.get("files")) {
			if (file.get("path").asString().equals(path)) {
				return file;
			}
		}
		throw new AssertionError("No signature status of " + path + " in " + signatures);
	}

	private String cosignKey() {
		return "-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, utf8("\n")).encodeToString(this.cosign.getPublic().getEncoded()) + "\n-----END PUBLIC KEY-----\n";
	}

	@Test
	void mavenRepositoriesSignArtifactsWithTheServerKey() throws Exception {
		this.repository("{\"name\":\"sig-sign\",\"type\":\"maven\"}");
		this.repository("{\"name\":\"sig-plain\",\"type\":\"maven\"}");
		this.repository("{\"name\":\"sig-pypi-scope\",\"type\":\"pypi\"}");
		this.settings("sig-sign", "{\"signing.enabled\":true}");
		this.expect(400, "PATCH", "/api/repositories/pypi/sig-pypi-scope/settings", this.admin, "{\"signing.enabled\":true}");

		byte[] jar = utf8("the jar");
		this.expect(201, this.sendBytes("PUT", "/maven/sig-sign/" + JAR, this.admin, jar));
		String publicKey = this.expect(200, "GET", "/maven/sig-sign/public.key", this.admin, null).body();
		String signature = this.expect(200, "GET", "/maven/sig-sign/" + JAR + ".asc", this.admin, null).body();
		assertTrue(signature.startsWith("-----BEGIN PGP SIGNATURE-----"), signature);
		var verified = OpenPgpVerifier.verifyArtifact(new ByteArrayInputStream(jar), utf8(signature), OpenPgpVerifier.publicKeys(publicKey));
		assertEquals(SignatureStatus.VALID, verified.statusValue(), verified.detail());
		assertEquals(signature, this.expect(200, "GET", "/maven/sig-sign/" + JAR + ".asc", this.admin, null).body(), "the signature is made once and stored");
		assertEquals(hex("SHA-1", utf8(signature)), this.expect(200, "GET", "/maven/sig-sign/" + JAR + ".asc.sha1", this.admin, null).body());
		JsonNode key = Json.parse(this.expect(200, "GET", "/api/repositories/maven/sig-sign/signing-key", this.admin, null).body());
		assertEquals(verified.keyFingerprint(), key.get("fingerprint").asString());
		assertEquals("public.key", key.get("path").asString());
		assertTrue(file(this.signatures("sig-sign", "net.example:lib", "1.0.0"), JAR).get("serverSigned").asBoolean());

		// An uploaded signature is kept as it was uploaded and wins over the signature of the server
		byte[] pom = utf8("<project/>");
		byte[] pomSignature = sign(this.alice, pom);
		this.expect(201, this.sendBytes("PUT", "/maven/sig-sign/net/example/lib/1.0.0/lib-1.0.0.pom", this.admin, pom));
		this.expect(201, this.sendBytes("PUT", "/maven/sig-sign/net/example/lib/1.0.0/lib-1.0.0.pom.asc", this.admin, pomSignature));
		assertArrayEquals(pomSignature, this.expect(200, "GET", "/maven/sig-sign/net/example/lib/1.0.0/lib-1.0.0.pom.asc", this.admin, null).body().getBytes(StandardCharsets.UTF_8));
		assertFalse(file(this.signatures("sig-sign", "net.example:lib", "1.0.0"), "net/example/lib/1.0.0/lib-1.0.0.pom").get("serverSigned").asBoolean());

		// A promoted version is signed by the target, the uploaded signature is promoted with it
		this.repository("{\"name\":\"sig-sign-target\",\"type\":\"maven\"}");
		this.settings("sig-sign-target", "{\"signing.enabled\":true}");
		this.expect(200, "POST", "/api/repositories/maven/sig-sign/promote", this.admin, "{\"target\":\"sig-sign-target\",\"packageName\":\"net.example:lib\",\"version\":\"1.0.0\"}");
		// The promoted file is created anew, its signature is dated at the promotion and verifies with the same key
		String promoted = this.expect(200, "GET", "/maven/sig-sign-target/" + JAR + ".asc", this.admin, null).body();
		assertEquals(SignatureStatus.VALID, OpenPgpVerifier.verifyArtifact(new ByteArrayInputStream(jar), utf8(promoted), OpenPgpVerifier.publicKeys(publicKey)).statusValue());
		assertArrayEquals(pomSignature, this.expect(200, "GET", "/maven/sig-sign-target/net/example/lib/1.0.0/lib-1.0.0.pom.asc", this.admin, null).body().getBytes(StandardCharsets.UTF_8));

		// A repository that does not sign serves neither signatures nor the key
		this.expect(201, this.sendBytes("PUT", "/maven/sig-plain/" + JAR, this.admin, jar));
		this.expect(404, "GET", "/maven/sig-plain/" + JAR + ".asc", this.admin, null);
		this.expect(404, "GET", "/maven/sig-plain/public.key", this.admin, null);
		this.expect(404, "GET", "/api/repositories/maven/sig-plain/signing-key", this.admin, null);
		assertEquals(0, this.signatures("sig-plain", "net.example:lib", "1.0.0").get("files").size());
	}

	@Test
	void mavenRepositoriesRequireValidSignatures() throws Exception {
		this.repository("{\"name\":\"sig-require\",\"type\":\"maven\"}");
		this.settings("sig-require", "{\"signatures.policy\":\"require\"}");
		JsonNode added = this.trust("sig-require", this.alice.armoredPublicKey());
		assertEquals(this.alice.fingerprint(), added.get(0).get("fingerprint").asString());
		assertEquals("LArtifactory Maven artifact signing key", added.get(0).get("userIds").get(0).asString());
		this.expect(400, "POST", "/api/repositories/maven/sig-require/trusted-keys", this.admin, "{\"key\":" + json(this.cosignKey()) + "}");

		// Maven deploys the artifact before its signature, the artifact is stored but only served with a valid signature
		byte[] jar = utf8("required jar");
		byte[] pom = utf8("<project><version>1.0.0</version></project>");
		String metadata = "<metadata><groupId>net.example</groupId><artifactId>lib</artifactId><versioning><latest>1.0.0</latest><release>1.0.0</release>"
			+ "<versions><version>1.0.0</version></versions></versioning></metadata>";
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/" + JAR, this.admin, jar));
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/net/example/lib/1.0.0/lib-1.0.0.pom", this.admin, pom));
		HttpResponse<String> refused = this.expect(403, "GET", "/maven/sig-require/" + JAR, this.admin, null);
		assertTrue(refused.body().contains("has no signature"), refused.body());
		this.expect(404, "GET", "/maven/sig-require/net/example/lib/maven-metadata.xml", this.admin, null);
		// The metadata is the last upload of a deploy, it fails the deploy while an artifact has no valid signature
		HttpResponse<String> deploy = this.expect(400, this.sendBytes("PUT", "/maven/sig-require/net/example/lib/maven-metadata.xml", this.admin, utf8(metadata)));
		assertTrue(deploy.body().contains("lib-1.0.0.jar") && deploy.body().contains("lib-1.0.0.pom"), deploy.body());
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/" + JAR + ".asc", this.admin, sign(this.alice, jar)));
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/net/example/lib/1.0.0/lib-1.0.0.pom.asc", this.admin, sign(this.alice, pom)));
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/net/example/lib/maven-metadata.xml", this.admin, utf8(metadata)));
		assertEquals("required jar", this.expect(200, "GET", "/maven/sig-require/" + JAR, this.admin, null).body());
		assertTrue(this.expect(200, "GET", "/maven/sig-require/net/example/lib/maven-metadata.xml", this.admin, null).body().contains("<version>1.0.0</version>"));
		JsonNode status = file(this.signatures("sig-require", "net.example:lib", "1.0.0"), JAR);
		assertEquals("valid", status.get("check").get("status").asString());
		assertEquals(this.alice.fingerprint(), status.get("check").get("signatures").get(0).get("keyFingerprint").asString());
		assertEquals(JAR + ".asc", status.get("check").get("signatures").get(0).get("reference").asString());

		// A signature of a key the repository does not trust, valid once the key is trusted and refused again once it is removed
		byte[] other = utf8("mallory jar");
		String otherJar = "net/example/lib/2.0.0/lib-2.0.0.jar";
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/" + otherJar, this.admin, other));
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/" + otherJar + ".asc", this.admin, sign(this.mallory, other)));
		assertTrue(this.expect(403, "GET", "/maven/sig-require/" + otherJar, this.admin, null).body().contains("does not trust"));
		assertEquals("unknown-key", file(this.signatures("sig-require", "net.example:lib", "2.0.0"), otherJar).get("check").get("status").asString());
		this.trust("sig-require", this.mallory.armoredPublicKey());
		this.expect(200, "GET", "/maven/sig-require/" + otherJar, this.admin, null);
		this.expect(204, "DELETE", "/api/repositories/maven/sig-require/trusted-keys/" + this.mallory.fingerprint(), this.admin, null);
		this.expect(403, "GET", "/maven/sig-require/" + otherJar, this.admin, null);
		this.expect(404, "DELETE", "/api/repositories/maven/sig-require/trusted-keys/" + this.mallory.fingerprint(), this.admin, null);
		// A changed artifact does not match its signature
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/net/example/lib/3.0.0/lib-3.0.0.jar", this.admin, other));
		this.expect(201, this.sendBytes("PUT", "/maven/sig-require/net/example/lib/3.0.0/lib-3.0.0.jar.asc", this.admin, sign(this.alice, jar)));
		assertTrue(this.expect(403, "GET", "/maven/sig-require/net/example/lib/3.0.0/lib-3.0.0.jar", this.admin, null).body().contains("invalid signature"));

		// The web ui uploads every file of a version at once, the signatures are checked before anything is stored
		Map<String, String> coordinates = Map.of("groupId", "net.example", "artifactId", "ui", "version", "1.0.0");
		byte[] uiJar = utf8("ui jar");
		byte[] uiPom = utf8("<project><groupId>net.example</groupId><artifactId>ui</artifactId><version>1.0.0</version></project>");
		this.expect(400, this.upload("sig-require", coordinates, List.of(new Part("file", "ui.jar", uiJar), new Part("pom", "pom.xml", uiPom))));
		this.expect(404, "GET", "/maven/sig-require/net/example/ui/1.0.0/ui-1.0.0.jar", this.admin, null);
		this.expect(201, this.upload("sig-require", coordinates, List.of(new Part("file", "ui.jar", uiJar), new Part("pom", "pom.xml", uiPom),
			new Part("extra0", "ui.jar.asc", sign(this.alice, uiJar)), new Part("extra1", "pom.xml.asc", sign(this.alice, uiPom)))));
		this.expect(200, "GET", "/maven/sig-require/net/example/ui/1.0.0/ui-1.0.0.jar.asc", this.admin, null);
		assertEquals("ui jar", this.expect(200, "GET", "/maven/sig-require/net/example/ui/1.0.0/ui-1.0.0.jar", this.admin, null).body());

		// A promotion into the repository needs the signatures as well
		this.repository("{\"name\":\"sig-staging\",\"type\":\"maven\"}");
		this.expect(201, this.sendBytes("PUT", "/maven/sig-staging/net/example/staged/1.0.0/staged-1.0.0.jar", this.admin, uiJar));
		this.expect(400, "POST", "/api/repositories/maven/sig-staging/promote", this.admin, "{\"target\":\"sig-require\",\"packageName\":\"net.example:staged\",\"version\":\"1.0.0\"}");
		this.expect(201, this.sendBytes("PUT", "/maven/sig-staging/net/example/staged/1.0.0/staged-1.0.0.jar.asc", this.admin, sign(this.alice, uiJar)));
		this.expect(200, "POST", "/api/repositories/maven/sig-staging/promote", this.admin, "{\"target\":\"sig-require\",\"packageName\":\"net.example:staged\",\"version\":\"1.0.0\"}");
		this.expect(200, "GET", "/maven/sig-require/net/example/staged/1.0.0/staged-1.0.0.jar", this.admin, null);

		// The verify policy records the result and serves every file
		this.repository("{\"name\":\"sig-verify\",\"type\":\"maven\"}");
		this.settings("sig-verify", "{\"signatures.policy\":\"verify\"}");
		this.expect(201, this.sendBytes("PUT", "/maven/sig-verify/" + JAR, this.admin, jar));
		this.expect(200, "GET", "/maven/sig-verify/" + JAR, this.admin, null);
		assertEquals("unsigned", file(this.signatures("sig-verify", "net.example:lib", "1.0.0"), JAR).get("check").get("status").asString());
		this.expect(201, this.sendBytes("PUT", "/maven/sig-verify/" + JAR + ".asc", this.admin, sign(this.alice, jar)));
		assertEquals("unknown-key", file(this.signatures("sig-verify", "net.example:lib", "1.0.0"), JAR).get("check").get("status").asString());
		this.trust("sig-verify", this.alice.armoredPublicKey());
		assertEquals("valid", file(this.signatures("sig-verify", "net.example:lib", "1.0.0"), JAR).get("check").get("status").asString());

		JsonNode audit = Json.parse(this.expect(200, "GET", "/api/audit?repository=sig-verify&action=repository.key.add", this.admin, null).body());
		assertEquals(1, audit.size());
	}

	@Test
	void pypiUploadsCarryTheirSignature() throws Exception {
		this.repository("{\"name\":\"sig-pypi\",\"type\":\"pypi\"}");
		this.settings("sig-pypi", "{\"signatures.policy\":\"require\"}");
		this.trust("sig-pypi", this.alice.armoredPublicKey());
		byte[] sdist = utf8("sdist content");
		assertTrue(this.twine("demo-1.0.tar.gz", sdist, null).body().contains("has no signature"));
		assertEquals(400, this.twine("demo-1.0.tar.gz", sdist, sign(this.mallory, sdist)).statusCode());
		byte[] signature = sign(this.alice, sdist);
		this.expect(200, this.twine("demo-1.0.tar.gz", sdist, signature));
		assertArrayEquals(signature, this.expect(200, "GET", "/pypi/sig-pypi/packages/demo-1.0.tar.gz.asc", this.admin, null).body().getBytes(StandardCharsets.UTF_8));
		JsonNode status = file(this.signatures("sig-pypi", "demo", "1.0"), "packages/demo-1.0.tar.gz");
		assertEquals("valid", status.get("check").get("status").asString());
		assertEquals(this.alice.fingerprint(), status.get("check").get("signatures").get(0).get("keyFingerprint").asString());
	}

	@Test
	void pypiRequiredSignaturesCoverPromotedAndExistingFiles() throws Exception {
		this.repository("{\"name\":\"sig-pypi-release\",\"type\":\"pypi\"}");
		this.repository("{\"name\":\"sig-pypi-staging\",\"type\":\"pypi\"}");

		// A file stored before the policy was set to require is no longer served or listed
		byte[] early = utf8("early sdist");
		this.expect(200, this.twine("sig-pypi-release", "early", "1.0", early, null));
		this.expect(200, "GET", "/pypi/sig-pypi-release/packages/early-1.0.tar.gz", this.reader, null);
		this.settings("sig-pypi-release", "{\"signatures.policy\":\"require\"}");
		this.trust("sig-pypi-release", this.alice.armoredPublicKey());
		assertTrue(this.expect(403, "GET", "/pypi/sig-pypi-release/packages/early-1.0.tar.gz", this.reader, null).body().contains("has no signature"));
		this.expect(403, "GET", "/pypi/sig-pypi-release/packages/early/early-1.0.tar.gz", this.reader, null);
		this.expect(404, "GET", "/pypi/sig-pypi-release/simple/early/", this.reader, null);

		// A promotion of an unsigned file from a repository without policy is refused, a signed one is promoted with its signature
		byte[] unsigned = utf8("staged unsigned");
		this.expect(200, this.twine("sig-pypi-staging", "staged", "1.0", unsigned, null));
		HttpResponse<String> refused = this.expect(400, "POST", "/api/repositories/pypi/sig-pypi-staging/promote", this.admin, "{\"target\":\"sig-pypi-release\",\"packageName\":\"staged\",\"version\":\"1.0\"}");
		assertTrue(refused.body().contains("has no signature"), refused.body());
		this.expect(404, "GET", "/pypi/sig-pypi-release/packages/staged-1.0.tar.gz", this.reader, null);
		byte[] foreign = utf8("staged foreign");
		this.expect(200, this.twine("sig-pypi-staging", "staged", "2.0", foreign, sign(this.mallory, foreign)));
		this.expect(400, "POST", "/api/repositories/pypi/sig-pypi-staging/promote", this.admin, "{\"target\":\"sig-pypi-release\",\"packageName\":\"staged\",\"version\":\"2.0\"}");
		byte[] signed = utf8("staged signed");
		this.expect(200, this.twine("sig-pypi-staging", "staged", "3.0", signed, sign(this.alice, signed)));
		this.expect(200, "POST", "/api/repositories/pypi/sig-pypi-staging/promote", this.admin, "{\"target\":\"sig-pypi-release\",\"packageName\":\"staged\",\"version\":\"3.0\"}");
		assertEquals("staged signed", this.expect(200, "GET", "/pypi/sig-pypi-release/packages/staged-3.0.tar.gz", this.reader, null).body());
		assertTrue(this.expect(200, "GET", "/pypi/sig-pypi-release/simple/staged/", this.reader, null).body().contains("staged-3.0.tar.gz"));

		// A file whose key was removed is refused again
		this.expect(204, "DELETE", "/api/repositories/pypi/sig-pypi-release/trusted-keys/" + this.alice.fingerprint(), this.admin, null);
		this.expect(403, "GET", "/pypi/sig-pypi-release/packages/staged-3.0.tar.gz", this.reader, null);
	}

	//region OCI

	private String pushBlob(String repository, String image, byte[] content) throws Exception {
		this.expect(201, this.sendBytes("POST", "/v2/" + repository + "/" + image + "/blobs/uploads/?digest=" + sha256(content), this.admin, content));
		return sha256(content);
	}

	private String pushManifest(String repository, String image, String reference, String mediaType, byte[] manifest) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + "/v2/" + repository + "/" + image + "/manifests/" + reference))
			.PUT(HttpRequest.BodyPublishers.ofByteArray(manifest)).header("Authorization", this.admin).header("Content-Type", mediaType).build();
		this.expect(201, this.client.send(request, HttpResponse.BodyHandlers.ofString()));
		return sha256(manifest);
	}

	private String pushImage(String repository, String image, String tag, String content) throws Exception {
		byte[] layer = utf8(content);
		byte[] config = utf8("{\"architecture\":\"amd64\",\"os\":\"linux\",\"content\":\"" + content + "\"}");
		this.pushBlob(repository, image, layer);
		this.pushBlob(repository, image, config);
		byte[] manifest = utf8("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + sha256(config)
			+ "\",\"size\":" + config.length + "},\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar\",\"digest\":\"" + sha256(layer) + "\",\"size\":" + layer.length + "}]}");
		return this.pushManifest(repository, image, tag, MANIFEST_TYPE, manifest);
	}

	/**
	 * Signs a manifest like cosign 2: a simple signing payload as layer of a manifest at the tag {@code sha256-<hex>.sig}, the signature in the layer annotation.<br>
	 */
	private String cosignSign(String repository, String image, String digest, KeyPair pair) throws Exception {
		byte[] payload = utf8("{\"critical\":{\"identity\":{\"docker-reference\":\"localhost/" + image + "\"},\"image\":{\"docker-manifest-digest\":\"" + digest
			+ "\"},\"type\":\"cosign container image signature\"},\"optional\":null}");
		Signature signer = Signature.getInstance("SHA256withECDSA");
		signer.initSign(pair.getPrivate());
		signer.update(payload);
		String signature = Base64.getEncoder().encodeToString(signer.sign());
		byte[] config = utf8("{\"architecture\":\"\",\"os\":\"\",\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[]}}");
		this.pushBlob(repository, image, payload);
		this.pushBlob(repository, image, config);
		// cosign adds a signature to the layers of the manifest at the tag, the earlier signatures are kept
		String tag = digest.replace(':', '-') + ".sig";
		StringBuilder layers = new StringBuilder();
		HttpResponse<String> existing = this.send("GET", "/v2/" + repository + "/" + image + "/manifests/" + tag, this.admin, null);
		if (existing.statusCode() == 200) {
			for (JsonNode layer : Json.parse(existing.body()).get("layers")) {
				layers.append(Json.write(layer)).append(',');
			}
		}
		layers.append("{\"mediaType\":\"application/vnd.dev.cosign.simplesigning.v1+json\",\"digest\":\"").append(sha256(payload)).append("\",\"size\":").append(payload.length)
			.append(",\"annotations\":{\"dev.cosignproject.cosign/signature\":\"").append(signature).append("\"}}");
		byte[] manifest = utf8("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + sha256(config)
			+ "\",\"size\":" + config.length + "},\"layers\":[" + layers + "]}");
		return this.pushManifest(repository, image, tag, MANIFEST_TYPE, manifest);
	}

	private int pull(String repository, String image, String reference) throws Exception {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + "/v2/" + repository + "/" + image + "/manifests/" + reference))
			.header("Authorization", this.reader).header("Accept", MANIFEST_TYPE + ", " + INDEX_TYPE).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofString()).statusCode();
	}

	@Test
	void ociRepositoriesVerifyCosignSignatures() throws Exception {
		this.repository("{\"name\":\"sig-oci\",\"type\":\"oci\",\"publicRead\":true}");
		this.settings("sig-oci", "{\"signatures.policy\":\"require\"}");
		JsonNode added = this.trust("sig-oci", this.cosignKey());
		assertEquals("cosign", added.get(0).get("kind").asString());
		String fingerprint = added.get(0).get("fingerprint").asString();
		this.expect(400, "POST", "/api/repositories/oci/sig-oci/trusted-keys", this.admin, "{\"key\":" + json(this.alice.armoredPublicKey()) + "}");

		// An image is pushed before cosign signs it, it is refused until the signature arrived
		String signed = this.pushImage("sig-oci", "team/app", "1.0", "signed");
		HttpResponse<String> refused = this.expect(403, "GET", "/v2/sig-oci/team/app/manifests/1.0", this.reader, null);
		assertTrue(refused.body().contains("DENIED") && refused.body().contains("has no signature"), refused.body());
		// A caller that may push reads the unsigned manifest, cosign reads the manifest it signs
		this.expect(200, "GET", "/v2/sig-oci/team/app/manifests/1.0", this.admin, null);
		this.cosignSign("sig-oci", "team/app", signed, this.cosign);
		assertEquals(200, this.pull("sig-oci", "team/app", "1.0"));
		assertEquals(200, this.pull("sig-oci", "team/app", signed));
		// The signature stays pullable, the clients that verify pull it
		assertEquals(200, this.pull("sig-oci", "team/app", signed.replace(':', '-') + ".sig"));
		JsonNode status = file(this.signatures("sig-oci", "team/app", signed), signed);
		assertEquals("valid", status.get("check").get("status").asString());
		assertEquals("cosign", status.get("check").get("signatures").get(0).get("format").asString());
		assertEquals(fingerprint, status.get("check").get("signatures").get(0).get("keyFingerprint").asString());

		// A signature of another key, and a second signature that moves the cosign tag without redeploys
		KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
		generator.initialize(new ECGenParameterSpec("secp256r1"));
		KeyPair other = generator.generateKeyPair();
		String foreign = this.pushImage("sig-oci", "team/app", "2.0", "foreign");
		this.cosignSign("sig-oci", "team/app", foreign, other);
		assertEquals(403, this.pull("sig-oci", "team/app", "2.0"));
		assertEquals("unknown-key", file(this.signatures("sig-oci", "team/app", foreign), foreign).get("check").get("status").asString());
		this.cosignSign("sig-oci", "team/app", foreign, this.cosign);
		assertEquals(200, this.pull("sig-oci", "team/app", "2.0"));

		// A platform manifest is pullable through a valid signed index that lists it
		String platform = this.pushImage("sig-oci", "team/multi", "amd64", "platform");
		byte[] index = utf8("{\"schemaVersion\":2,\"mediaType\":\"" + INDEX_TYPE + "\",\"manifests\":[{\"mediaType\":\"" + MANIFEST_TYPE + "\",\"digest\":\"" + platform
			+ "\",\"size\":100,\"platform\":{\"architecture\":\"amd64\",\"os\":\"linux\"}}]}");
		String indexDigest = this.pushManifest("sig-oci", "team/multi", "1.0", INDEX_TYPE, index);
		assertEquals(403, this.pull("sig-oci", "team/multi", "1.0"));
		assertEquals(403, this.pull("sig-oci", "team/multi", platform));
		this.cosignSign("sig-oci", "team/multi", indexDigest, this.cosign);
		assertEquals(200, this.pull("sig-oci", "team/multi", "1.0"));
		assertEquals(200, this.pull("sig-oci", "team/multi", platform));

		// Notation signatures are detected, a COSE envelope is not verified
		String notarized = this.pushImage("sig-oci", "team/notary", "1.0", "notary");
		byte[] envelope = utf8("cose envelope");
		byte[] empty = utf8("{}");
		this.pushBlob("sig-oci", "team/notary", envelope);
		this.pushBlob("sig-oci", "team/notary", empty);
		byte[] referrer = utf8("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\",\"artifactType\":\"application/vnd.cncf.notary.signature\",\"config\":{\"mediaType\":\"application/vnd.oci.empty.v1+json\",\"digest\":\""
			+ sha256(empty) + "\",\"size\":2},\"layers\":[{\"mediaType\":\"application/cose\",\"digest\":\"" + sha256(envelope) + "\",\"size\":" + envelope.length + "}],\"subject\":{\"mediaType\":\""
			+ MANIFEST_TYPE + "\",\"digest\":\"" + notarized + "\",\"size\":100}}");
		String referrerDigest = this.pushManifest("sig-oci", "team/notary", sha256(referrer), MANIFEST_TYPE, referrer);
		JsonNode notation = file(this.signatures("sig-oci", "team/notary", notarized), notarized).get("check");
		assertEquals("unverified", notation.get("status").asString());
		assertEquals("notation", notation.get("signatures").get(0).get("format").asString());
		assertEquals(referrerDigest, notation.get("signatures").get(0).get("reference").asString());
		assertEquals(403, this.pull("sig-oci", "team/notary", "1.0"));
		assertEquals(200, this.pull("sig-oci", "team/notary", referrerDigest), "a referrer stays pullable");

		// A member that requires signatures refuses its unsigned images also through a virtual repository
		this.repository("{\"name\":\"sig-oci-virtual\",\"type\":\"oci\",\"members\":[\"sig-oci\"]}");
		assertEquals(200, this.pull("sig-oci-virtual", "team/app", "1.0"));
		assertEquals(403, this.pull("sig-oci-virtual", "team/notary", "1.0"));

		// A remote repository verifies the signatures of its upstream with its own keys, the payloads are read from the upstream
		this.repository("{\"name\":\"sig-oci-upstream\",\"type\":\"oci\",\"publicRead\":true}");
		this.cosignSign("sig-oci-upstream", "team/app", this.pushImage("sig-oci-upstream", "team/app", "1.0", "upstream"), this.cosign);
		this.pushImage("sig-oci-upstream", "team/unsigned", "1.0", "unsigned");
		this.repository("{\"name\":\"sig-oci-remote\",\"type\":\"oci\",\"remote\":{\"url\":\"" + this.base + "/oci/sig-oci-upstream\",\"cacheEnabled\":false}}");
		assertEquals(200, this.pull("sig-oci-remote", "team/unsigned", "1.0"), "the remote repository does not verify by default");
		this.settings("sig-oci-remote", "{\"signatures.policy\":\"require\"}");
		this.trust("sig-oci-remote", this.cosignKey());
		assertEquals(200, this.pull("sig-oci-remote", "team/app", "1.0"));
		assertEquals(403, this.pull("sig-oci-remote", "team/unsigned", "1.0"));

		// A promotion takes the signatures along, a target that requires signatures serves the image
		this.repository("{\"name\":\"sig-oci-target\",\"type\":\"oci\"}");
		this.settings("sig-oci-target", "{\"signatures.policy\":\"require\"}");
		this.trust("sig-oci-target", this.cosignKey());
		this.expect(200, "POST", "/api/repositories/oci/sig-oci/promote", this.admin, "{\"target\":\"sig-oci-target\",\"packageName\":\"team/app\",\"version\":\"1.0\"}");
		assertEquals(200, this.pull("sig-oci-target", "team/app", "1.0"));
	}
	@Test
	void ociSignatureRequirementIsNotBypassedByTheShapeOfAnImage() throws Exception {
		this.repository("{\"name\":\"sig-oci-bypass\",\"type\":\"oci\",\"publicRead\":true}");
		this.settings("sig-oci-bypass", "{\"signatures.policy\":\"require\"}");
		this.trust("sig-oci-bypass", this.cosignKey());
		String target = this.pushImage("sig-oci-bypass", "team/app", "1.0", "base");

		// An ordinary image with a subject is no referrer, OCI 1.1 allows a subject in any image manifest and runtimes run it
		byte[] layer = utf8("unsigned layer");
		byte[] config = utf8("{\"architecture\":\"amd64\",\"os\":\"linux\"}");
		this.pushBlob("sig-oci-bypass", "team/app", layer);
		this.pushBlob("sig-oci-bypass", "team/app", config);
		String image = "{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + sha256(config)
			+ "\",\"size\":" + config.length + "},\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar\",\"digest\":\"" + sha256(layer) + "\",\"size\":" + layer.length + "}]";
		this.pushManifest("sig-oci-bypass", "team/app", "latest", MANIFEST_TYPE, utf8(image + ",\"subject\":{\"mediaType\":\"" + MANIFEST_TYPE + "\",\"digest\":\"" + target + "\",\"size\":1}}"));
		assertEquals(403, this.pull("sig-oci-bypass", "team/app", "latest"));

		// The tag decides nothing, an image pushed to the always mutable signature tag of a digest is checked like any other image
		String signatureTag = "sha256-" + "ab".repeat(32) + ".sig";
		String tagged = this.pushManifest("sig-oci-bypass", "team/app", signatureTag, MANIFEST_TYPE, utf8(image + "}"));
		assertEquals(403, this.pull("sig-oci-bypass", "team/app", signatureTag));
		assertEquals(403, this.pull("sig-oci-bypass", "team/app", tagged));

		// A manifest with a signature artifact type but a filesystem layer is no referrer either
		this.pushManifest("sig-oci-bypass", "team/app", "typed", MANIFEST_TYPE, utf8(image + ",\"artifactType\":\"application/vnd.dev.cosign.artifact.sig.v1+json\"}"));
		assertEquals(403, this.pull("sig-oci-bypass", "team/app", "typed"));

		// A signature tag only accepts a manifest that keeps the current signatures, so a caller that may push can not drop a valid signature
		this.cosignSign("sig-oci-bypass", "team/app", target, this.cosign);
		assertEquals(200, this.pull("sig-oci-bypass", "team/app", "1.0"));
		String cosignTag = target.replace(':', '-') + ".sig";
		byte[] empty = utf8("{}");
		this.pushBlob("sig-oci-bypass", "team/app", empty);
		byte[] replacement = utf8("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + sha256(empty)
			+ "\",\"size\":2},\"layers\":[]}");
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + "/v2/sig-oci-bypass/team/app/manifests/" + cosignTag))
			.PUT(HttpRequest.BodyPublishers.ofByteArray(replacement)).header("Authorization", this.admin).header("Content-Type", MANIFEST_TYPE).build();
		this.expect(409, this.client.send(request, HttpResponse.BodyHandlers.ofString()));
		assertEquals(200, this.pull("sig-oci-bypass", "team/app", "1.0"));

		// Keeping every layer digest is not enough, the signature is the annotation of the layer descriptor and the layer blob is the unsigned payload
		HttpResponse<String> current = this.send("GET", "/v2/sig-oci-bypass/team/app/manifests/" + cosignTag, this.admin, null);
		assertEquals(200, current.statusCode());
		ObjectNode stripped = (ObjectNode) Json.parse(current.body());
		for (JsonNode descriptor : stripped.get("layers")) {
			((ObjectNode) descriptor).remove("annotations");
		}
		request = HttpRequest.newBuilder(URI.create(this.base + "/v2/sig-oci-bypass/team/app/manifests/" + cosignTag))
			.PUT(HttpRequest.BodyPublishers.ofByteArray(utf8(Json.write(stripped)))).header("Authorization", this.admin).header("Content-Type", MANIFEST_TYPE).build();
		this.expect(409, this.client.send(request, HttpResponse.BodyHandlers.ofString()));
		assertEquals(200, this.pull("sig-oci-bypass", "team/app", "1.0"));

		// cosign adds another signature by appending a layer and keeping the current descriptors, which still moves the tag
		this.cosignSign("sig-oci-bypass", "team/app", target, this.cosign);
		HttpResponse<String> signed = this.send("GET", "/v2/sig-oci-bypass/team/app/manifests/" + cosignTag, this.admin, null);
		assertEquals(2, Json.parse(signed.body()).get("layers").size());
		assertEquals(200, this.pull("sig-oci-bypass", "team/app", "1.0"));
	}
	//endregion

	//region Requests

	private record Part(String name, String fileName, byte[] content) {}

	private HttpResponse<String> multipart(String path, Map<String, String> fields, List<Part> files) throws IOException, InterruptedException {
		String boundary = "----lartifactory" + UUID.randomUUID();
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		for (Map.Entry<String, String> field : fields.entrySet()) {
			body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field.getKey() + "\"\r\n\r\n" + field.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
		}
		for (Part file : files) {
			body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + file.name() + "\"; filename=\"" + file.fileName() + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
			body.writeBytes(file.content());
			body.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
		}
		body.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + path)).POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
			.header("Authorization", this.admin).header("Content-Type", "multipart/form-data; boundary=" + boundary).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> upload(String repository, Map<String, String> fields, List<Part> files) throws IOException, InterruptedException {
		return this.multipart(TestRepositories.path(this.client, this.base, this.admin, repository) + "/upload", fields, files);
	}

	private HttpResponse<String> twine(String fileName, byte[] content, byte[] signature) throws IOException, InterruptedException {
		return this.twine("sig-pypi", fileName, "demo", "1.0", content, signature);
	}

	private HttpResponse<String> twine(String repository, String name, String version, byte[] content, byte[] signature) throws IOException, InterruptedException {
		return this.twine(repository, name + "-" + version + ".tar.gz", name, version, content, signature);
	}

	private HttpResponse<String> twine(String repository, String fileName, String name, String version, byte[] content, byte[] signature) throws IOException, InterruptedException {
		List<Part> files = new ArrayList<>(List.of(new Part("content", fileName, content)));
		if (signature != null) {
			files.add(new Part("gpg_signature", fileName + ".asc", signature));
		}
		return this.multipart("/pypi/" + repository + "/", Map.of(":action", "file_upload", "name", name, "version", version, "filetype", "sdist"), files);
	}

	private HttpResponse<String> expect(int status, HttpResponse<String> response) {
		assertEquals(status, response.statusCode(), response.request().method() + " " + response.request().uri() + ": " + response.body());
		return response;
	}

	private HttpResponse<String> expect(int status, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		return this.expect(status, this.send(method, path, authorization, body));
	}

	private HttpResponse<String> sendBytes(String method, String path, String authorization, byte[] body) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.ofByteArray(body)).header("Authorization", authorization).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> send(String method, String path, String authorization, String body) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path))
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (authorization != null) {
			builder.header("Authorization", authorization);
		}
		if (body != null) {
			builder.header("Content-Type", "application/json");
		}
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}
	//endregion
}
