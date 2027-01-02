package net.luis.artifactory;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.luis.artifactory.config.*;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.repository.SigningKey;
import net.luis.artifactory.repository.OpenPgpVerifier;
import net.luis.artifactory.util.Json;
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the remote and virtual repositories of OCI and Debian against a server with a PostgreSQL container, skipped if docker is not available.<br>
 * <p>
 *     The OCI upstream is a fake registry on {@code localhost} that requires the bearer token flow, hands out tokens from a realm on {@code 127.0.0.1}
 *     and redirects blob downloads to a "cdn" on {@code 127.0.0.1}, so the token flow, the credentials of the realm and redirects to another host are covered
 *     without the public internet. The Debian upstream is a local repository of the same server, whose indexes are signed with the key of the server.
 *     The metadata time to live is 0, so every tag and every {@code Release} is revalidated with the upstream.
 * </p>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OciDebianProxyIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";
	private static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";
	private static final String TOKEN = "fake-token-1";

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path storage;
	@TempDir
	static Path otherKey;

	private final HttpClient client = HttpClient.newHttpClient();
	private final Map<String, byte[]> registryManifests = new ConcurrentHashMap<>();
	private final Map<String, byte[]> registryBlobs = new ConcurrentHashMap<>();
	/**
	 * The digests of the blobs the blob storage sends without {@code Content-Length}, chunked.<br>
	 */
	private final Set<String> chunkedBlobs = ConcurrentHashMap.newKeySet();
	private final Map<String, String> registryTags = new ConcurrentHashMap<>();
	private final Map<String, byte[]> files = new ConcurrentHashMap<>();
	private final List<Request> requests = new CopyOnWriteArrayList<>();
	private final AtomicInteger tokenRequests = new AtomicInteger();
	private volatile boolean registryDown;
	private Application.Server server;
	private HttpServer upstream;
	private String base;
	private String admin;
	private String upstreamUrl;
	private String otherHostUrl;

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private static String sha256(byte[] data) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
	}

	private static byte[] manifest(byte[] config, byte[] layer) throws Exception {
		return ("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + sha256(config) + "\",\"size\":" + config.length + "},"
			+ "\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar\",\"digest\":\"" + sha256(layer) + "\",\"size\":" + layer.length + "}]}").getBytes(StandardCharsets.UTF_8);
	}

	private static byte[] tarEntry(String name, byte[] content) {
		byte[] header = new byte[512];
		System.arraycopy(name.getBytes(StandardCharsets.US_ASCII), 0, header, 0, name.length());
		System.arraycopy("0000644\0".getBytes(StandardCharsets.US_ASCII), 0, header, 100, 8);
		System.arraycopy(String.format("%011o\0", content.length).getBytes(StandardCharsets.US_ASCII), 0, header, 124, 12);
		header[156] = '0';
		System.arraycopy("ustar".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 5);
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		output.writeBytes(header);
		output.writeBytes(content);
		output.writeBytes(new byte[(512 - content.length % 512) % 512]);
		return output.toByteArray();
	}

	private static byte[] arMember(String name, byte[] content) {
		String header = String.format("%-16s%-12s%-6s%-6s%-8s%-10s`\n", name, "0", "0", "0", "100644", content.length);
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		output.writeBytes(header.getBytes(StandardCharsets.US_ASCII));
		output.writeBytes(content);
		if (content.length % 2 == 1) {
			output.write('\n');
		}
		return output.toByteArray();
	}

	private static byte[] deb(String name, String version, String architecture, String description) throws IOException {
		String control = "Package: " + name + "\nVersion: " + version + "\nArchitecture: " + architecture + "\nMaintainer: Tests <tests@example.com>\nDescription: " + description + "\n";
		ByteArrayOutputStream tar = new ByteArrayOutputStream();
		tar.writeBytes(tarEntry("./", new byte[0]));
		tar.writeBytes(tarEntry("./control", control.getBytes(StandardCharsets.UTF_8)));
		tar.writeBytes(new byte[1024]);
		ByteArrayOutputStream gzipped = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(gzipped)) {
			gzip.write(tar.toByteArray());
		}
		ByteArrayOutputStream deb = new ByteArrayOutputStream();
		deb.writeBytes("!<arch>\n".getBytes(StandardCharsets.US_ASCII));
		deb.writeBytes(arMember("debian-binary", "2.0\n".getBytes(StandardCharsets.US_ASCII)));
		deb.writeBytes(arMember("control.tar.gz", gzipped.toByteArray()));
		deb.writeBytes(arMember("data.tar.gz", description.getBytes(StandardCharsets.UTF_8)));
		return deb.toByteArray();
	}

	/**
	 * Returns the hash of a file of a {@code Release} below the section of the algorithm.<br>
	 */
	private static String releaseHash(String release, String algorithm, String path) {
		boolean section = false;
		for (String line : release.split("\n")) {
			if (!line.startsWith(" ")) {
				section = line.equals(algorithm + ":");
				continue;
			}
			String[] parts = line.strip().split("\\s+");
			if (section && parts[2].equals(path)) {
				return parts[0];
			}
		}
		throw new AssertionError(path + " is not listed below " + algorithm);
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
			EnvKeys.REMOTE_METADATA_TTL, "0",
			EnvKeys.DEBIAN_ARCHITECTURES, "amd64"
		)));
		this.server = Application.start(config, new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), MailSender.disabled());
		this.base = "http://localhost:" + this.server.port();
		this.admin = basic("admin", ADMIN_PASSWORD);

		this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.upstream.createContext("/", this::answer);
		this.upstream.start();
		this.upstreamUrl = "http://localhost:" + this.upstream.getAddress().getPort();
		this.otherHostUrl = "http://127.0.0.1:" + this.upstream.getAddress().getPort();
	}

	@AfterAll
	void stop() {
		if (this.server != null) {
			this.server.stop();
		}
		if (this.upstream != null) {
			this.upstream.stop(0);
		}
	}

	/**
	 * The fake upstreams: a registry below {@code /v2/} with its token realm at {@code /token} and its blob storage at {@code /cdn/}, and plain files.<br>
	 */
	private void answer(HttpExchange exchange) throws IOException {
		String path = exchange.getRequestURI().getRawPath();
		String authorization = exchange.getRequestHeaders().getFirst("Authorization");
		this.requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestHeaders().getFirst("Host"), path, authorization));
		try (exchange) {
			if (path.startsWith("/files/")) {
				this.respond(exchange, 200, "application/octet-stream", this.files.get(path.substring("/files".length())));
			} else if (this.registryDown) {
				exchange.sendResponseHeaders(500, -1);
			} else if (path.equals("/token")) {
				this.tokenRequests.incrementAndGet();
				boolean valid = "service=fake&scope=repository:team/app:pull".equals(exchange.getRequestURI().getQuery()) && basic("up", "secret").equals(authorization);
				this.respond(exchange, valid ? 200 : 401, "application/json", valid ? ("{\"token\":\"" + TOKEN + "\",\"expires_in\":300}").getBytes(StandardCharsets.UTF_8) : null);
			} else if (path.startsWith("/cdn/") && this.chunkedBlobs.contains(path.substring("/cdn/".length()))) {
				exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
				exchange.sendResponseHeaders(200, 0);
				exchange.getResponseBody().write(this.registryBlobs.get(path.substring("/cdn/".length())));
			} else if (path.startsWith("/cdn/")) {
				this.respond(exchange, 200, "application/octet-stream", this.registryBlobs.get(path.substring("/cdn/".length())));
			} else if (path.startsWith("/v2/")) {
				this.registry(exchange, path.substring("/v2/".length()), authorization);
			} else {
				exchange.sendResponseHeaders(404, -1);
			}
		}
	}

	private void registry(HttpExchange exchange, String path, String authorization) throws IOException {
		if (!("Bearer " + TOKEN).equals(authorization)) {
			exchange.getResponseHeaders().add("WWW-Authenticate", "Bearer realm=\"" + this.otherHostUrl + "/token\",service=\"fake\",scope=\"repository:team/app:pull\"");
			exchange.sendResponseHeaders(401, -1);
			return;
		}
		boolean head = "HEAD".equals(exchange.getRequestMethod());
		if (path.startsWith("team/app/manifests/")) {
			String reference = path.substring("team/app/manifests/".length());
			String digest = reference.startsWith("sha256:") ? reference : this.registryTags.get(reference);
			byte[] manifest = digest == null ? null : this.registryManifests.get(digest);
			if (manifest == null) {
				exchange.sendResponseHeaders(404, -1);
				return;
			}
			exchange.getResponseHeaders().add("Docker-Content-Digest", digest);
			exchange.getResponseHeaders().add("Content-Type", MANIFEST_TYPE);
			if (head) {
				exchange.sendResponseHeaders(200, -1);
			} else {
				this.respond(exchange, 200, MANIFEST_TYPE, manifest);
			}
		} else if (path.startsWith("team/app/blobs/")) {
			String digest = path.substring("team/app/blobs/".length());
			if (!this.registryBlobs.containsKey(digest)) {
				exchange.sendResponseHeaders(404, -1);
				return;
			}
			exchange.getResponseHeaders().add("Location", this.otherHostUrl + "/cdn/" + digest);
			exchange.sendResponseHeaders(307, -1);
		} else if (path.equals("team/app/tags/list")) {
			List<String> tags = new ArrayList<>(new TreeSet<>(this.registryTags.keySet()));
			String query = Objects.requireNonNullElse(exchange.getRequestURI().getQuery(), "");
			if (query.contains("n=1")) {
				String last = query.contains("last=") ? query.substring(query.indexOf("last=") + 5) : null;
				tags = tags.stream().filter(tag -> last == null || tag.compareTo(last) > 0).limit(1).toList();
				exchange.getResponseHeaders().add("Link", "</v2/team/app/tags/list?n=1&last=" + tags.getFirst() + ">; rel=\"next\"");
			}
			this.respond(exchange, 200, "application/json", ("{\"name\":\"team/app\",\"tags\":[" + String.join(",", tags.stream().map(tag -> "\"" + tag + "\"").toList()) + "]}").getBytes(StandardCharsets.UTF_8));
		} else {
			exchange.sendResponseHeaders(404, -1);
		}
	}

	private void respond(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
		if (body == null) {
			exchange.sendResponseHeaders(status == 200 ? 404 : status, -1);
			return;
		}
		exchange.getResponseHeaders().set("Content-Type", contentType);
		exchange.sendResponseHeaders(status, body.length);
		exchange.getResponseBody().write(body);
	}

	@Test
	void ociRemoteUsesTheTokenFlowAndCachesByDigest() throws Exception {
		byte[] config = "{\"architecture\":\"amd64\"}".getBytes(StandardCharsets.UTF_8);
		byte[] layer = "layer-1".getBytes(StandardCharsets.UTF_8);
		byte[] manifest = manifest(config, layer);
		byte[] layer2 = "layer-2".getBytes(StandardCharsets.UTF_8);
		byte[] manifest2 = manifest(config, layer2);
		for (byte[] blob : List.of(config, layer, layer2)) {
			this.registryBlobs.put(sha256(blob), blob);
		}
		this.registryManifests.put(sha256(manifest), manifest);
		this.registryManifests.put(sha256(manifest2), manifest2);
		this.registryTags.put("1.0", sha256(manifest));
		this.registryTags.put("2.0", sha256(manifest2));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"oci-remote\",\"type\":\"oci\",\"remote\":{\"url\":\"" + this.upstreamUrl + "\",\"cacheEnabled\":true,\"username\":\"up\",\"password\":\"secret\"}}");

		HttpResponse<byte[]> pulled = this.sendBytes("GET", "/v2/oci-remote/team/app/manifests/1.0", Map.of("Authorization", this.admin, "Accept", MANIFEST_TYPE));
		assertEquals(200, pulled.statusCode());
		assertArrayEquals(manifest, pulled.body());
		assertEquals(sha256(manifest), pulled.headers().firstValue("Docker-Content-Digest").orElse(null));
		assertEquals(MANIFEST_TYPE, pulled.headers().firstValue("Content-Type").orElse(null));
		assertArrayEquals(layer, this.sendBytes("GET", "/v2/oci-remote/team/app/blobs/" + sha256(layer), Map.of("Authorization", this.admin)).body());
		assertArrayEquals(config, this.sendBytes("GET", "/v2/oci-remote/team/app/blobs/" + sha256(config), Map.of("Authorization", this.admin)).body());
		HttpResponse<byte[]> head = this.sendBytes("HEAD", "/v2/oci-remote/team/app/blobs/" + sha256(layer), Map.of("Authorization", this.admin));
		assertEquals(String.valueOf(layer.length), head.headers().firstValue("Content-Length").orElse(null), "a cached blob is served with its size");

		assertEquals(1, this.tokenRequests.get(), "the token is fetched once and kept until it expires");
		assertTrue(this.requests.stream().filter(request -> request.path().startsWith("/cdn/")).allMatch(request -> request.authorization() == null), "the redirect to another host gets no credentials");
		assertTrue(this.requests.stream().filter(request -> request.path().equals("/token")).allMatch(request -> basic("up", "secret").equals(request.authorization())), "the realm gets the upstream credentials");

		JsonNode packages = Json.parse(this.expect(200, "GET", "/api/repositories/oci/oci-remote/packages", this.admin, null).body());
		assertEquals("team/app", packages.get(0).get("name").asString());
		assertEquals(sha256(manifest), packages.get(0).get("tags").get("1.0").asString(), "the tag of the cached image is shown");
		assertTrue(this.expect(200, "GET", "/oci/oci-remote/v2/_catalog", this.admin, null).body().contains("team/app"), "the catalog lists the cached images");

		// Tags are resolved again once their digest expired, a moved tag is followed
		this.registryTags.put("1.0", sha256(manifest2));
		assertEquals(sha256(manifest2), this.sendBytes("GET", "/v2/oci-remote/team/app/manifests/1.0", Map.of("Authorization", this.admin)).headers().firstValue("Docker-Content-Digest").orElse(null));
		HttpResponse<String> tags = this.expect(200, "GET", "/v2/oci-remote/team/app/tags/list?n=1", this.admin, null);
		assertEquals("[\"1.0\"]", Json.parse(tags.body()).get("tags").toString());
		assertEquals("oci-remote/team/app", Json.parse(tags.body()).get("name").asString(), "the tag list has the client side name");
		assertEquals("<" + this.base + "/v2/oci-remote/team/app/tags/list?n=1&last=1.0>; rel=\"next\"", tags.headers().firstValue("Link").orElse(null), "the next page links the repository");
		assertEquals(404, this.send("GET", "/v2/oci-remote/team/app/referrers/" + sha256(manifest), this.admin, null).statusCode(), "an upstream without the referrers api");

		// Read only: pushes and deletes answer UNSUPPORTED
		HttpResponse<String> push = this.sendBody("PUT", "/v2/oci-remote/team/app/manifests/3.0", this.admin, MANIFEST_TYPE, manifest);
		assertEquals(405, push.statusCode());
		assertEquals("UNSUPPORTED", Json.parse(push.body()).get("errors").get(0).get("code").asString());
		assertEquals(405, this.send("DELETE", "/v2/oci-remote/team/app/manifests/1.0", this.admin, null).statusCode());

		// Stale fallback: the upstream fails, the stored digest of the tag and the cached manifest and blobs are served
		this.registryDown = true;
		try {
			assertEquals(sha256(manifest2), this.sendBytes("GET", "/v2/oci-remote/team/app/manifests/1.0", Map.of("Authorization", this.admin)).headers().firstValue("Docker-Content-Digest").orElse(null));
			assertArrayEquals(layer, this.sendBytes("GET", "/v2/oci-remote/team/app/blobs/" + sha256(layer), Map.of("Authorization", this.admin)).body());
			assertEquals(200, this.send("GET", "/v2/oci-remote/team/app/tags/list", this.admin, null).statusCode(), "the cached tags are listed");
		} finally {
			this.registryDown = false;
		}

		// A blob that does not match its digest is rejected and not cached
		byte[] broken = "broken".getBytes(StandardCharsets.UTF_8);
		this.registryBlobs.put(sha256("expected".getBytes(StandardCharsets.UTF_8)), broken);
		assertEquals(502, this.send("GET", "/v2/oci-remote/team/app/blobs/" + sha256("expected".getBytes(StandardCharsets.UTF_8)), this.admin, null).statusCode());

		// A cached manifest is deleted with the management api and fetched again
		this.expect(204, "DELETE", "/api/repositories/oci/oci-remote/packages?package=team/app&version=" + sha256(manifest), this.admin, null);
		assertEquals(200, this.send("GET", "/v2/oci-remote/team/app/manifests/" + sha256(manifest), this.admin, null).statusCode());

		// Without caching manifests and blobs are passed through
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"oci-stream\",\"type\":\"oci\",\"remote\":{\"url\":\"" + this.upstreamUrl + "\",\"cacheEnabled\":false,\"username\":\"up\",\"password\":\"secret\"}}");
		assertArrayEquals(manifest2, this.sendBytes("GET", "/v2/oci-stream/team/app/manifests/2.0", Map.of("Authorization", this.admin)).body());
		assertArrayEquals(layer2, this.sendBytes("GET", "/v2/oci-stream/team/app/blobs/" + sha256(layer2), Map.of("Authorization", this.admin)).body());
		assertEquals("[]", this.expect(200, "GET", "/api/repositories/oci/oci-stream/packages", this.admin, null).body());

		// A passed through blob that does not match its digest aborts the transfer, a chunked response must not end as if it were complete
		byte[] large = new byte[1024 * 1024];
		new Random(11).nextBytes(large);
		String claimed = sha256("claimed".getBytes(StandardCharsets.UTF_8));
		this.registryBlobs.put(claimed, large);
		this.chunkedBlobs.add(claimed);
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + "/v2/oci-stream/team/app/blobs/" + claimed)).header("Authorization", this.admin).GET().build();
		HttpResponse<InputStream> mismatch = this.client.send(request, HttpResponse.BodyHandlers.ofInputStream());
		assertEquals(200, mismatch.statusCode(), "the response was committed before the mismatch was known");
		assertTrue(mismatch.headers().firstValue("Content-Length").isEmpty());
		ByteArrayOutputStream partial = new ByteArrayOutputStream();
		assertThrows(IOException.class, () -> {
			try (InputStream body = mismatch.body()) {
				body.transferTo(partial);
			}
		}, "the transfer fails instead of ending normally");
		assertTrue(partial.size() < large.length, "the last chunk is held back, " + partial.size() + " bytes");
	}

	@Test
	void ociVirtualResolvesMembersInOrder() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"oci-up\",\"type\":\"oci\"}");
		byte[] upConfig = "{\"up\":true}".getBytes(StandardCharsets.UTF_8);
		byte[] upLayer = "up-layer".getBytes(StandardCharsets.UTF_8);
		this.push("oci-up", "demo", "1.0", upConfig, upLayer);
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"oci-hub\",\"type\":\"oci\",\"remote\":{\"url\":\"" + this.base + "/oci/oci-up\",\"cacheEnabled\":true,\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}}");
		assertArrayEquals(manifest(upConfig, upLayer), this.sendBytes("GET", "/v2/oci-hub/demo/manifests/1.0", Map.of("Authorization", this.admin)).body(), "a remote of a repository with a path prefix");
		HttpResponse<byte[]> head = this.sendBytes("HEAD", "/v2/oci-hub/demo/blobs/" + sha256(upLayer), Map.of("Authorization", this.admin));
		assertEquals(200, head.statusCode());
		assertEquals(String.valueOf(upLayer.length), head.headers().firstValue("Content-Length").orElse(null), "a blob that is not cached yet is answered by the upstream");

		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"oci-own\",\"type\":\"oci\"}");
		byte[] ownConfig = "{\"own\":true}".getBytes(StandardCharsets.UTF_8);
		byte[] ownLayer = "own-layer".getBytes(StandardCharsets.UTF_8);
		this.push("oci-own", "demo", "2.0", ownConfig, ownLayer);
		this.push("oci-own", "other", "1.0", ownConfig, ownLayer);
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"oci-all\",\"type\":\"oci\",\"members\":[\"oci-own\",\"oci-hub\"]}");

		assertArrayEquals(manifest(upConfig, upLayer), this.sendBytes("GET", "/v2/oci-all/demo/manifests/1.0", Map.of("Authorization", this.admin)).body(), "the manifest of the remote member");
		assertArrayEquals(manifest(ownConfig, ownLayer), this.sendBytes("GET", "/v2/oci-all/demo/manifests/2.0", Map.of("Authorization", this.admin)).body(), "the manifest of the local member");
		assertArrayEquals(upLayer, this.sendBytes("GET", "/v2/oci-all/demo/blobs/" + sha256(upLayer), Map.of("Authorization", this.admin)).body());
		assertArrayEquals(ownLayer, this.sendBytes("GET", "/oci/oci-all/v2/demo/blobs/" + sha256(ownLayer), Map.of("Authorization", this.admin)).body());
		assertEquals("[\"1.0\",\"2.0\"]", Json.parse(this.expect(200, "GET", "/v2/oci-all/demo/tags/list", this.admin, null).body()).get("tags").toString(), "the tags of all members");
		String catalog = this.expect(200, "GET", "/oci/oci-all/v2/_catalog", this.admin, null).body();
		assertTrue(catalog.contains("\"demo\"") && catalog.contains("\"other\""), catalog);
		assertTrue(this.expect(200, "GET", "/v2/_catalog", this.admin, null).body().contains("oci-all/other"), "the catalog of the host lists the images of virtual repositories");
		assertEquals(405, this.sendBody("PUT", "/v2/oci-all/demo/manifests/3.0", this.admin, MANIFEST_TYPE, manifest(ownConfig, ownLayer)).statusCode());

		// A member serves only the images its patterns allow
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"oci-reader\",\"password\":\"oci-reader-pass-1\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"oci-all\",\"username\":\"oci-reader\",\"level\":\"READ\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"oci-hub\",\"username\":\"oci-reader\",\"level\":\"READ\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"oci-own\",\"username\":\"oci-reader\",\"pattern\":\"other\",\"level\":\"READ\"}");
		String reader = basic("oci-reader", "oci-reader-pass-1");
		assertEquals(404, this.send("GET", "/v2/oci-all/demo/manifests/2.0", reader, null).statusCode());
		assertEquals(200, this.send("GET", "/v2/oci-all/demo/manifests/1.0", reader, null).statusCode());
		assertEquals(200, this.send("GET", "/v2/oci-all/other/manifests/1.0", reader, null).statusCode());
		assertEquals("[\"1.0\"]", Json.parse(this.expect(200, "GET", "/v2/oci-all/demo/tags/list", reader, null).body()).get("tags").toString());
	}

	@Test
	void debianRemoteVerifiesTheUpstreamAndSignsAgain() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"deb-up\",\"type\":\"debian\"}");
		byte[] app = deb("lat-app", "2.0-1", "amd64", "upstream app");
		this.expect(201, this.sendBody("PUT", "/debian/deb-up/pool/stable/main/upload.deb", this.admin, null, deb("lat-lib", "1.0-1", "all", "upstream lib")));
		this.expect(201, this.sendBody("PUT", "/debian/deb-up/pool/stable/main/upload.deb", this.admin, null, app));
		String key = this.expect(200, "GET", "/debian/deb-up/public.key", this.admin, null).body();
		PGPPublicKeyRingCollection keys = OpenPgpVerifier.publicKeys(key);
		String remote = "\"url\":\"" + this.base + "/debian/deb-up\",\"cacheEnabled\":true,\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"";
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"deb-remote\",\"type\":\"debian\",\"remote\":{" + remote + ",\"upstreamKey\":" + Json.write(key) + "}}");
		assertEquals(key.strip(), Json.parse(this.expect(200, "GET", "/api/repositories/debian/deb-remote", this.admin, null).body()).get("remote").get("upstreamKey").asString());

		// The release is verified against the upstream key and signed again with the key of this server
		String inRelease = this.expect(200, "GET", "/debian/deb-remote/dists/stable/InRelease", this.admin, null).body();
		String text = OpenPgpVerifier.verifyClearSigned(inRelease, keys);
		assertTrue(text.contains("Origin: deb-up"), "the release text of the upstream is kept");
		String release = this.expect(200, "GET", "/debian/deb-remote/dists/stable/Release", this.admin, null).body();
		assertEquals(text, release);
		OpenPgpVerifier.verifyDetached(release.getBytes(StandardCharsets.UTF_8), this.expect(200, "GET", "/debian/deb-remote/dists/stable/Release.gpg", this.admin, null).body(), keys);

		// Indexes are served by path and by hash, checked against the release
		String packages = this.expect(200, "GET", "/debian/deb-remote/dists/stable/main/binary-amd64/Packages", this.admin, null).body();
		assertEquals(this.expect(200, "GET", "/debian/deb-up/dists/stable/main/binary-amd64/Packages", this.admin, null).body(), packages);
		assertEquals(packages, this.expect(200, "GET", "/debian/deb-remote/dists/stable/main/binary-amd64/by-hash/SHA512/" + releaseHash(release, "SHA512", "main/binary-amd64/Packages"), this.admin, null).body());
		assertEquals(packages, this.expect(200, "GET", "/debian/deb-remote/dists/stable/main/binary-amd64/by-hash/SHA256/" + releaseHash(release, "SHA256", "main/binary-amd64/Packages"), this.admin, null).body());
		assertEquals(404, this.send("GET", "/debian/deb-remote/dists/stable/main/binary-amd64/Packages.bz2", this.admin, null).statusCode(), "an index the release does not list");

		// Pool files are checked against the index and cached with their version
		String filename = packages.lines().filter(line -> line.startsWith("Filename: ") && line.contains("lat-app")).findFirst().orElseThrow().substring("Filename: ".length());
		assertArrayEquals(app, this.sendBytes("GET", "/debian/deb-remote/" + filename, Map.of("Authorization", this.admin)).body());
		JsonNode cached = Json.parse(this.expect(200, "GET", "/api/repositories/debian/deb-remote/packages/lat-app", this.admin, null).body());
		assertEquals("2.0-1", cached.get("versions").get(0).get("version").asString());
		assertEquals(405, this.sendBody("PUT", "/debian/deb-remote/pool/stable/main/upload.deb", this.admin, null, app).statusCode());

		// A release that does not verify against the configured key is rejected
		String wrongKey = SigningKey.load(SigningKey.Purpose.DEBIAN, null, null, otherKey).armoredPublicKey();
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"deb-wrong\",\"type\":\"debian\",\"remote\":{" + remote + ",\"upstreamKey\":" + Json.write(wrongKey) + "}}");
		assertEquals(502, this.send("GET", "/debian/deb-wrong/dists/stable/InRelease", this.admin, null).statusCode());

		// Without an upstream key the indexes are passed through unchanged
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"deb-pass\",\"type\":\"debian\",\"remote\":{" + remote + "}}");
		assertEquals(this.expect(200, "GET", "/debian/deb-up/dists/stable/InRelease", this.admin, null).body(), this.expect(200, "GET", "/debian/deb-pass/dists/stable/InRelease", this.admin, null).body());

		// Keys are validated and only accepted for debian repositories
		assertEquals(400, this.send("POST", "/api/repositories", this.admin, "{\"name\":\"deb-invalid\",\"type\":\"debian\",\"remote\":{" + remote + ",\"upstreamKey\":\"not a key\"}}").statusCode());
		assertEquals(400, this.send("POST", "/api/repositories", this.admin, "{\"name\":\"npm-key\",\"type\":\"npm\",\"remote\":{\"url\":\"https://registry.npmjs.org\",\"upstreamKey\":" + Json.write(key) + "}}").statusCode());
		this.expect(200, "PATCH", "/api/repositories/debian/deb-wrong", this.admin, "{\"remote\":{\"url\":\"" + this.base + "/debian/deb-up\",\"upstreamKey\":\"\"}}");
		assertTrue(Json.parse(this.expect(200, "GET", "/api/repositories/debian/deb-wrong", this.admin, null).body()).get("remote").get("upstreamKey").isNull(), "an empty key removes it");

		// Virtual: the indexes of all members, the first member wins per package, version and architecture
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"deb-own\",\"type\":\"debian\"}");
		byte[] ownLib = deb("lat-lib", "1.0-1", "all", "own lib");
		this.expect(201, this.sendBody("PUT", "/debian/deb-own/pool/stable/main/upload.deb", this.admin, null, ownLib));
		this.expect(201, this.sendBody("PUT", "/debian/deb-own/pool/stable/main/upload.deb", this.admin, null, deb("lat-own", "1.0-1", "amd64", "own package")));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"deb-all\",\"type\":\"debian\",\"members\":[\"deb-own\",\"deb-remote\"]}");
		String merged = OpenPgpVerifier.verifyClearSigned(this.expect(200, "GET", "/debian/deb-all/dists/stable/InRelease", this.admin, null).body(), keys);
		assertTrue(merged.contains("Origin: deb-all"), merged);
		String mergedPackages = this.expect(200, "GET", "/debian/deb-all/dists/stable/main/binary-amd64/Packages", this.admin, null).body();
		assertTrue(mergedPackages.contains("Package: lat-app") && mergedPackages.contains("Package: lat-own"), mergedPackages);
		assertEquals(1, mergedPackages.split("Package: lat-lib\n").length - 1, "one entry per package, version and architecture");
		assertTrue(mergedPackages.contains("SHA256: " + sha256(ownLib).substring("sha256:".length())), "the entry of the first member");
		assertEquals(mergedPackages, this.expect(200, "GET", "/debian/deb-all/dists/stable/main/binary-amd64/by-hash/SHA256/" + releaseHash(merged, "SHA256", "main/binary-amd64/Packages"), this.admin, null).body());
		assertArrayEquals(app, this.sendBytes("GET", "/debian/deb-all/" + filename, Map.of("Authorization", this.admin)).body(), "a package of the remote member");
		assertArrayEquals(ownLib, this.sendBytes("GET", "/debian/deb-all/pool/stable/main/l/lat-lib/lat-lib_1.0-1_all.deb", Map.of("Authorization", this.admin)).body(), "the package of the first member");

		// A change of a member generates the indexes again
		this.expect(201, this.sendBody("PUT", "/debian/deb-own/pool/stable/main/upload.deb", this.admin, null, deb("lat-own", "1.1-1", "amd64", "own package")));
		assertTrue(this.expect(200, "GET", "/debian/deb-all/dists/stable/main/binary-amd64/Packages", this.admin, null).body().contains("Version: 1.1-1"));
		assertEquals(405, this.send("DELETE", "/debian/deb-all/pool/stable/main/l/lat-lib/lat-lib_1.0-1_all.deb", this.admin, null).statusCode());
	}

	@Test
	void debianRemoteRejectsIndexesThatDoNotMatchTheRelease() throws Exception {
		byte[] index = "Package: demo\nVersion: 1.0\nArchitecture: amd64\nFilename: pool/main/d/demo/demo_1.0_amd64.deb\nSize: 4\nSHA256: 00\n".getBytes(StandardCharsets.UTF_8);
		String release = "Origin: fake\nSuite: stable\nCodename: stable\nArchitectures: amd64\nComponents: main\nSHA256:\n "
			+ sha256(index).substring("sha256:".length()) + " " + index.length + " main/binary-amd64/Packages\n";
		this.files.put("/dists/stable/InRelease", ("-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA512\n\n" + release + "-----BEGIN PGP SIGNATURE-----\n\nunverified\n-----END PGP SIGNATURE-----\n").getBytes(StandardCharsets.UTF_8));
		this.files.put("/dists/stable/main/binary-amd64/Packages", "Package: tampered\n".getBytes(StandardCharsets.UTF_8));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"deb-fake\",\"type\":\"debian\",\"remote\":{\"url\":\"" + this.upstreamUrl + "/files\",\"cacheEnabled\":true}}");
		assertEquals(200, this.send("GET", "/debian/deb-fake/dists/stable/InRelease", this.admin, null).statusCode());
		assertEquals(502, this.send("GET", "/debian/deb-fake/dists/stable/main/binary-amd64/Packages", this.admin, null).statusCode(), "an index that does not match the hash of the release");
		this.files.put("/dists/stable/main/binary-amd64/Packages", index);
		assertArrayEquals(index, this.sendBytes("GET", "/debian/deb-fake/dists/stable/main/binary-amd64/Packages", Map.of("Authorization", this.admin)).body());
		assertEquals(401, this.send("GET", "/debian/deb-fake/dists/stable/InRelease", null, null).statusCode(), "a private remote repository requires credentials");
	}

	private void push(String repository, String image, String tag, byte[] config, byte[] layer) throws Exception {
		for (byte[] blob : List.of(config, layer)) {
			this.expect(201, this.sendBody("POST", "/v2/" + repository + "/" + image + "/blobs/uploads/?digest=" + sha256(blob), this.admin, null, blob));
		}
		this.expect(201, this.sendBody("PUT", "/v2/" + repository + "/" + image + "/manifests/" + tag, this.admin, MANIFEST_TYPE, manifest(config, layer)));
	}

	private void expect(int status, HttpResponse<String> response) {
		assertEquals(status, response.statusCode(), response.uri() + ": " + response.body());
	}

	private HttpResponse<String> expect(int status, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		HttpResponse<String> response = this.send(method, path, authorization, body);
		assertEquals(status, response.statusCode(), method + " " + path + ": " + response.body());
		return response;
	}

	private HttpResponse<byte[]> sendBytes(String method, String path, Map<String, String> headers) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.noBody());
		headers.forEach(builder::header);
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
	}

	private HttpResponse<String> sendBody(String method, String path, String authorization, String contentType, byte[] body) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.ofByteArray(body)).header("Authorization", authorization);
		if (contentType != null) {
			builder.header("Content-Type", contentType);
		}
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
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

	/**
	 * A request the fake upstream received.<br>
	 */
	private record Request(String method, String host, String path, String authorization) {}
}
