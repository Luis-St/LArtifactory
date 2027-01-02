package net.luis.artifactory;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import net.luis.artifactory.config.*;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.util.Json;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the remote and virtual repositories of npm, PyPI, NuGet and Cargo against a server with a PostgreSQL container, skipped if docker is not available.<br>
 * <p>
 *     The npm upstream is a local repository of the same server. PyPI, NuGet and Cargo use a fake upstream on {@code localhost} that links files
 *     on {@code 127.0.0.1}, so links to another host, the upstream credentials, gzip encoded registrations and referenced registration pages are covered
 *     without the public internet. The metadata time to live is 0, so every request revalidates the metadata with the upstream.
 * </p>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProxyIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path storage;

	private final HttpClient client = HttpClient.newHttpClient();
	private final Map<String, Answer> answers = new ConcurrentHashMap<>();
	private final Map<String, Streamed> streamed = new ConcurrentHashMap<>();
	private final List<Request> requests = new CopyOnWriteArrayList<>();
	private Application.Server server;
	private HttpServer upstream;
	private String base;
	private String admin;
	private String upstreamUrl;
	private String fileHostUrl;

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private static String hex(String algorithm, byte[] data) throws Exception {
		return HexFormat.of().formatHex(java.security.MessageDigest.getInstance(algorithm).digest(data));
	}

	private static byte[] gzip(String content) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
			gzip.write(content.getBytes(StandardCharsets.UTF_8));
		}
		return output.toByteArray();
	}

	private static String nuspec(String id, String version, String description) {
		return "<?xml version=\"1.0\"?><package xmlns=\"http://schemas.microsoft.com/packaging/2013/05/nuspec.xsd\"><metadata><id>" + id + "</id><version>" + version
			+ "</version><authors>tests</authors><description>" + description + "</description></metadata></package>";
	}

	private static byte[] nupkg(String id, String version, String description) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(output)) {
			zip.putNextEntry(new ZipEntry(id.toLowerCase(Locale.ROOT) + ".nuspec"));
			zip.write(nuspec(id, version, description).getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		return output.toByteArray();
	}

	private static String npmPublishBody(String name, String version, int tarballSize, String tag) {
		String data = Base64.getEncoder().encodeToString(new byte[tarballSize]);
		return "{\"name\":\"" + name + "\",\"versions\":{\"" + version + "\":{\"name\":\"" + name + "\",\"version\":\"" + version + "\",\"description\":\"" + name + " " + tarballSize + "\"}}," +
			"\"dist-tags\":{\"" + tag + "\":\"" + version + "\"},\"_attachments\":{\"" + name + "-" + version + ".tgz\":{\"data\":\"" + data + "\",\"length\":" + tarballSize + "}}}";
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

		this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.upstream.createContext("/", this::answer);
		this.upstream.start();
		this.upstreamUrl = "http://localhost:" + this.upstream.getAddress().getPort();
		this.fileHostUrl = "http://127.0.0.1:" + this.upstream.getAddress().getPort();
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

	private void answer(HttpExchange exchange) throws IOException {
		String path = exchange.getRequestURI().getRawPath();
		String host = exchange.getRequestHeaders().getFirst("Host");
		this.requests.add(new Request(host, path, exchange.getRequestHeaders().getFirst("Authorization"), exchange.getRequestHeaders().getFirst("If-None-Match")));
		Streamed stream = this.streamed.get(path);
		if (stream != null) {
			this.stream(exchange, stream);
			return;
		}
		Answer answer = this.answers.get(path);
		if (answer == null) {
			exchange.sendResponseHeaders(404, -1);
			exchange.close();
			return;
		}
		if (answer.status() != 200) {
			exchange.sendResponseHeaders(answer.status(), -1);
			exchange.close();
			return;
		}
		if (answer.etag() != null) {
			exchange.getResponseHeaders().add("ETag", answer.etag());
			if (answer.etag().equals(exchange.getRequestHeaders().getFirst("If-None-Match"))) {
				exchange.sendResponseHeaders(304, -1);
				exchange.close();
				return;
			}
		}
		exchange.getResponseHeaders().add("Content-Type", answer.contentType());
		if (answer.gzip()) {
			exchange.getResponseHeaders().add("Content-Encoding", "gzip");
		}
		exchange.sendResponseHeaders(200, answer.body().length);
		exchange.getResponseBody().write(answer.body());
		exchange.close();
	}

	/**
	 * Sends a body in chunks with a pause after each, without {@code Content-Length}, so the response is chunked like the one of many upstreams.<br>
	 */
	private void stream(HttpExchange exchange, Streamed stream) throws IOException {
		exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
		exchange.sendResponseHeaders(200, 0);
		try (OutputStream output = exchange.getResponseBody()) {
			for (int offset = 0; offset < stream.body().length; offset += stream.chunk()) {
				output.write(stream.body(), offset, Math.min(stream.chunk(), stream.body().length - offset));
				output.flush();
				Thread.sleep(stream.pauseMillis());
			}
			stream.sent().countDown();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private void serve(String path, String contentType, byte[] body) {
		this.answers.put(path, new Answer(200, contentType, body, false, null));
	}

	private void serve(String path, String contentType, String body) {
		this.serve(path, contentType, body.getBytes(StandardCharsets.UTF_8));
	}

	private List<Request> requestsTo(String path) {
		return this.requests.stream().filter(request -> request.path().equals(path)).toList();
	}

	@Test
	void npmRemoteAndVirtualRegistries() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"npm-up\",\"type\":\"npm\"}");
		this.expect(201, "PUT", "/npm/npm-up/shared", this.admin, npmPublishBody("shared", "1.0.0", 20, "latest"));
		this.expect(201, "PUT", "/npm/npm-up/shared", this.admin, npmPublishBody("shared", "2.0.0", 21, "latest"));
		this.expect(201, "PUT", "/npm/npm-up/@team%2fuplib", this.admin, npmPublishBody("@team/uplib", "1.0.0", 30, "latest"));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"npm-remote\",\"type\":\"npm\",\"remote\":{\"url\":\"" + this.base + "/npm/npm-up\",\"cacheEnabled\":true,\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}}");
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"npm-own\",\"type\":\"npm\"}");
		this.expect(201, "PUT", "/npm/npm-own/shared", this.admin, npmPublishBody("shared", "1.0.0", 16, "latest"));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"npm-all\",\"type\":\"npm\",\"members\":[\"npm-own\",\"npm-remote\"]}");

		// Remote: tarball urls point to the remote registry, the abbreviated packument is served for installs
		JsonNode packument = Json.parse(this.expect(200, "GET", "/npm/npm-remote/@team%2fuplib", this.admin, null).body());
		assertEquals(this.base + "/npm/npm-remote/@team/uplib/-/uplib-1.0.0.tgz", packument.get("versions").get("1.0.0").get("dist").get("tarball").asString());
		HttpResponse<String> abbreviated = this.sendHeaders("GET", "/npm/npm-remote/shared", Map.of("Authorization", this.admin, "Accept", "application/vnd.npm.install-v1+json; q=1.0, application/json; q=0.8"));
		assertEquals(200, abbreviated.statusCode());
		assertTrue(abbreviated.headers().firstValue("Content-Type").orElse("").startsWith("application/vnd.npm.install-v1+json"));
		assertFalse(Json.parse(abbreviated.body()).get("versions").get("1.0.0").has("description"), "the abbreviated packument has no description");
		assertEquals("2.0.0", Json.parse(this.expect(200, "GET", "/npm/npm-remote/-/package/shared/dist-tags", this.admin, null).body()).get("latest").asString());
		assertEquals("2.0.0", Json.parse(this.expect(200, "GET", "/npm/npm-remote/shared/latest", this.admin, null).body()).get("version").asString());
		HttpResponse<byte[]> tarball = this.sendBytes("GET", "/npm/npm-remote/@team/uplib/-/uplib-1.0.0.tgz", this.admin);
		assertEquals(200, tarball.statusCode());
		assertEquals(30, tarball.body().length);
		assertEquals(404, this.send("GET", "/npm/npm-remote/@team/uplib/-/uplib-9.0.0.tgz", this.admin, null).statusCode(), "a tarball the packument does not link");

		// The cached tarball is a version of the remote registry and can be deleted
		JsonNode listed = Json.parse(this.expect(200, "GET", "/api/repositories/npm/npm-remote/packages", this.admin, null).body());
		assertEquals("@team/uplib", listed.get(0).get("name").asString());
		assertEquals("1.0.0", listed.get(0).get("versions").get(0).get("version").asString());
		this.expect(204, "DELETE", "/api/repositories/npm/npm-remote/packages?package=@team/uplib&version=1.0.0", this.admin, null);
		assertEquals(30, this.sendBytes("GET", "/npm/npm-remote/@team/uplib/-/uplib-1.0.0.tgz", this.admin).body().length, "a deleted cached tarball is fetched again");

		// Remote and virtual registries are read only, signing in still works
		assertEquals(405, this.send("PUT", "/npm/npm-remote/other", this.admin, npmPublishBody("other", "1.0.0", 4, "latest")).statusCode());
		assertEquals(405, this.send("PUT", "/npm/npm-all/other", this.admin, npmPublishBody("other", "1.0.0", 4, "latest")).statusCode());
		assertEquals(201, this.send("PUT", "/npm/npm-all/-/user/org.couchdb.user:admin", null, "{\"name\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}").statusCode());

		// Virtual: versions of all members, the first member wins per version and per dist tag
		JsonNode merged = Json.parse(this.expect(200, "GET", "/npm/npm-all/shared", this.admin, null).body());
		assertEquals(Set.of("1.0.0", "2.0.0"), Set.copyOf(merged.get("versions").propertyNames()));
		assertEquals("1.0.0", merged.get("dist-tags").get("latest").asString());
		assertEquals(this.base + "/npm/npm-all/shared/-/shared-2.0.0.tgz", merged.get("versions").get("2.0.0").get("dist").get("tarball").asString());
		assertEquals(16, this.sendBytes("GET", "/npm/npm-all/shared/-/shared-1.0.0.tgz", this.admin).body().length, "the tarball of the first member");
		assertEquals(21, this.sendBytes("GET", "/npm/npm-all/shared/-/shared-2.0.0.tgz", this.admin).body().length, "a version only the remote member has");
		JsonNode search = Json.parse(this.expect(200, "GET", "/npm/npm-all/-/v1/search?text=shared", this.admin, null).body());
		assertEquals(1, search.get("objects").size(), search.toString());
		assertEquals("shared", search.get("objects").get(0).get("package").get("name").asString());

		// Stale fallback: the upstream rejects the credentials, the stored packument is served
		this.expect(200, "PATCH", "/api/repositories/npm/npm-remote", this.admin, "{\"remote\":{\"url\":\"" + this.base + "/npm/npm-up\",\"password\":\"wrong-password\"}}");
		assertEquals(200, this.send("GET", "/npm/npm-remote/@team%2fuplib", this.admin, null).statusCode(), "the stale packument is served");
	}

	@Test
	void npmVirtualRegistryRespectsPatterns() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"npm-a\",\"type\":\"npm\"}");
		this.expect(201, "PUT", "/npm/npm-a/visible", this.admin, npmPublishBody("visible", "1.0.0", 8, "latest"));
		this.expect(201, "PUT", "/npm/npm-a/hidden", this.admin, npmPublishBody("hidden", "1.0.0", 8, "latest"));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"npm-a-all\",\"type\":\"npm\",\"members\":[\"npm-a\"]}");
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"npm-reader\",\"password\":\"npm-reader-pass-1\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"npm-a-all\",\"username\":\"npm-reader\",\"level\":\"READ\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"npm-a\",\"username\":\"npm-reader\",\"pattern\":\"visible\",\"level\":\"READ\"}");
		String reader = basic("npm-reader", "npm-reader-pass-1");
		assertEquals(200, this.send("GET", "/npm/npm-a-all/visible", reader, null).statusCode());
		assertEquals(404, this.send("GET", "/npm/npm-a-all/hidden", reader, null).statusCode(), "a member only serves what its patterns allow");
		JsonNode search = Json.parse(this.expect(200, "GET", "/npm/npm-a-all/-/v1/search?text=", reader, null).body());
		assertEquals(1, search.get("objects").size(), search.toString());
	}

	@Test
	void pypiRemoteFollowsLinksToAnotherHostWithoutCredentials() throws Exception {
		byte[] wheel = "wheel-content".getBytes(StandardCharsets.UTF_8);
		byte[] sdist = "sdist-content".getBytes(StandardCharsets.UTF_8);
		this.serve("/files/demo_pkg-1.0-py3-none-any.whl", "application/octet-stream", wheel);
		this.serve("/files/demo-pkg-0.9.tar.gz", "application/octet-stream", sdist);
		this.serve("/files/demo_pkg-1.1-py3-none-any.whl", "application/octet-stream", wheel);
		this.serve("/simple/demo-pkg/", "text/html", "<!DOCTYPE html><html><body>"
			+ "<a href=\"" + this.fileHostUrl + "/files/demo_pkg-1.0-py3-none-any.whl#sha256=" + hex("SHA-256", wheel) + "\" data-requires-python=\"&gt;=3.8\">demo_pkg-1.0-py3-none-any.whl</a><br/>"
			+ "<a href=\"../../files/demo-pkg-0.9.tar.gz#sha256=" + hex("SHA-256", sdist) + "\" data-yanked=\"broken\">demo-pkg-0.9.tar.gz</a><br/>"
			+ "<a href=\"" + this.fileHostUrl + "/files/demo_pkg-1.1-py3-none-any.whl#sha256=" + "0".repeat(64) + "\">demo_pkg-1.1-py3-none-any.whl</a></body></html>");
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"pypi-remote\",\"type\":\"pypi\",\"remote\":{\"url\":\"" + this.upstreamUrl + "\",\"cacheEnabled\":true,\"username\":\"up\",\"password\":\"secret\"}}");

		String page = this.expect(200, "GET", "/pypi/pypi-remote/simple/demo-pkg/", this.admin, null).body();
		assertTrue(page.contains("href=\"../../packages/demo-pkg/demo_pkg-1.0-py3-none-any.whl#sha256=" + hex("SHA-256", wheel) + "\""), page);
		assertTrue(page.contains("data-requires-python=\"&gt;=3.8\""), page);
		assertTrue(page.contains("data-yanked=\"broken\""), page);
		HttpResponse<String> json = this.sendHeaders("GET", "/pypi/pypi-remote/simple/demo-pkg/", Map.of("Authorization", this.admin, "Accept", "application/vnd.pypi.simple.v1+json"));
		JsonNode files = Json.parse(json.body()).get("files");
		assertEquals(3, files.size());
		assertEquals("broken", files.get(1).get("yanked").asString());
		assertEquals("1.0", Json.parse(json.body()).get("meta").get("api-version").asString(), "an html upstream declares no sizes");

		HttpResponse<byte[]> download = this.sendBytes("GET", "/pypi/pypi-remote/packages/demo-pkg/demo_pkg-1.0-py3-none-any.whl", this.admin);
		assertEquals(200, download.statusCode());
		assertArrayEquals(wheel, download.body());
		assertEquals(200, this.sendBytes("GET", "/pypi/pypi-remote/packages/demo-pkg/demo-pkg-0.9.tar.gz", this.admin).statusCode(), "a link relative to the project page");
		assertEquals(502, this.send("GET", "/pypi/pypi-remote/packages/demo-pkg/demo_pkg-1.1-py3-none-any.whl", this.admin, null).statusCode(), "a file that does not match its hash");
		assertEquals(404, this.send("GET", "/pypi/pypi-remote/packages/demo-pkg/demo_pkg-2.0-py3-none-any.whl", this.admin, null).statusCode(), "a file the page does not link");

		String credentials = basic("up", "secret");
		assertTrue(this.requestsTo("/simple/demo-pkg/").stream().allMatch(request -> credentials.equals(request.authorization())), "the index gets the upstream credentials");
		List<Request> fileRequests = this.requestsTo("/files/demo_pkg-1.0-py3-none-any.whl");
		assertFalse(fileRequests.isEmpty());
		assertTrue(fileRequests.stream().allMatch(request -> request.host().startsWith("127.0.0.1") && request.authorization() == null), "another host never gets the credentials");

		JsonNode packages = Json.parse(this.expect(200, "GET", "/api/repositories/pypi/pypi-remote/packages", this.admin, null).body());
		assertEquals("demo-pkg", packages.get(0).get("name").asString());
		assertTrue(this.expect(200, "GET", "/pypi/pypi-remote/simple/", this.admin, null).body().contains("demo-pkg/"), "the project list lists cached projects");
		assertEquals(405, this.send("POST", "/pypi/pypi-remote/", this.admin, "{}").statusCode());

		// Virtual: the files of all members per project, all links point to the virtual repository
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"pypi-own\",\"type\":\"pypi\"}");
		assertEquals(200, this.pypiUpload("/pypi/pypi-own/", "demo-pkg", "2.0", "demo_pkg-2.0.tar.gz").statusCode());
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"pypi-all\",\"type\":\"pypi\",\"members\":[\"pypi-own\",\"pypi-remote\"]}");
		JsonNode virtual = Json.parse(this.sendHeaders("GET", "/pypi/pypi-all/simple/demo-pkg/", Map.of("Authorization", this.admin, "Accept", "application/vnd.pypi.simple.v1+json")).body());
		assertEquals(4, virtual.get("files").size(), virtual.toString());
		virtual.get("files").forEach(file -> assertTrue(file.get("url").asString().startsWith("../../packages/demo-pkg/"), file.toString()));
		assertEquals(200, this.sendBytes("GET", "/pypi/pypi-all/packages/demo-pkg/demo_pkg-2.0.tar.gz", this.admin).statusCode(), "the file of the local member");
		assertArrayEquals(wheel, this.sendBytes("GET", "/pypi/pypi-all/packages/demo-pkg/demo_pkg-1.0-py3-none-any.whl", this.admin).body(), "the file of the remote member");
	}

	@Test
	void pypiRemoteStreamsArtifactsWhileTheyAreStoredAndAbortsAMismatch() throws Exception {
		// Larger than the response buffer of the server, so its response is committed long before the upstream body ended
		byte[] wheel = new byte[1024 * 1024];
		new Random(7).nextBytes(wheel);
		Streamed good = new Streamed(wheel, 64 * 1024, 100);
		Streamed tampered = new Streamed(wheel, 64 * 1024, 20);
		Streamed left = new Streamed(wheel, 64 * 1024, 20);
		this.streamed.put("/stream-files/good-1.0-py3-none-any.whl", good);
		this.streamed.put("/stream-files/tampered-1.0-py3-none-any.whl", tampered);
		this.streamed.put("/stream-files/left-1.0-py3-none-any.whl", left);
		StringBuilder page = new StringBuilder("<!DOCTYPE html><html><body>");
		for (String name : List.of("good", "tampered", "left")) {
			String hash = "tampered".equals(name) ? "0".repeat(64) : hex("SHA-256", wheel);
			page.append("<a href=\"").append(this.fileHostUrl).append("/stream-files/").append(name).append("-1.0-py3-none-any.whl#sha256=").append(hash).append("\">")
				.append(name).append("-1.0-py3-none-any.whl</a><br/>");
		}
		this.serve("/simple/stream-pkg/", "text/html", page.append("</body></html>").toString());
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"pypi-stream\",\"type\":\"pypi\",\"remote\":{\"url\":\"" + this.upstreamUrl + "\",\"cacheEnabled\":true}}");
		this.expect(200, "GET", "/pypi/pypi-stream/simple/stream-pkg/", this.admin, null);
		
		// The first bytes reach the client while the upstream still sends, the whole file arrives and is cached
		HttpResponse<InputStream> download = this.sendStream("/pypi/pypi-stream/packages/stream-pkg/good-1.0-py3-none-any.whl");
		assertEquals(200, download.statusCode());
		try (InputStream body = download.body()) {
			assertTrue(body.read() >= 0);
			assertEquals(1, good.sent().getCount(), "the first byte arrived before the upstream sent the whole file");
			byte[] received = new byte[wheel.length];
			received[0] = wheel[0];
			assertEquals(wheel.length - 1, body.readNBytes(received, 1, wheel.length - 1));
			assertEquals(-1, body.read());
			assertArrayEquals(wheel, received);
		}
		assertArrayEquals(wheel, this.sendBytes("GET", "/pypi/pypi-stream/packages/stream-pkg/good-1.0-py3-none-any.whl", this.admin).body());
		assertEquals(1, this.requestsTo("/stream-files/good-1.0-py3-none-any.whl").size(), "the second download is served from the cache");
		
		// A mismatch after the response started aborts the transfer, without Content-Length the client must not see a complete body
		HttpResponse<InputStream> mismatch = this.sendStream("/pypi/pypi-stream/packages/stream-pkg/tampered-1.0-py3-none-any.whl");
		assertEquals(200, mismatch.statusCode(), "the response was committed before the mismatch was known");
		assertTrue(mismatch.headers().firstValue("Content-Length").isEmpty());
		ByteArrayOutputStream partial = new ByteArrayOutputStream();
		assertThrows(IOException.class, () -> {
			try (InputStream body = mismatch.body()) {
				body.transferTo(partial);
			}
		}, "the transfer fails instead of ending normally");
		assertTrue(partial.size() < wheel.length, "the last chunk is held back, " + partial.size() + " bytes");
		assertFalse(partial.toString(StandardCharsets.ISO_8859_1).contains("Internal server error"), "no error body is appended");
		assertEquals(200, this.sendStream("/pypi/pypi-stream/packages/stream-pkg/tampered-1.0-py3-none-any.whl").statusCode());
		assertEquals(2, this.requestsTo("/stream-files/tampered-1.0-py3-none-any.whl").size(), "the file that did not match was not cached");
		
		// A client that goes away does not stop the download, the file is cached all the same
		HttpResponse<InputStream> abandoned = this.sendStream("/pypi/pypi-stream/packages/stream-pkg/left-1.0-py3-none-any.whl");
		assertEquals(200, abandoned.statusCode());
		try (InputStream body = abandoned.body()) {
			assertTrue(body.read() >= 0);
		}
		assertTrue(left.sent().await(20, TimeUnit.SECONDS));
		long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
		while (!this.expect(200, "GET", "/api/repositories/pypi/pypi-stream/files", this.admin, null).body().contains("left-1.0-py3-none-any.whl") && System.nanoTime() < deadline) {
			Thread.sleep(50);
		}
		assertArrayEquals(wheel, this.sendBytes("GET", "/pypi/pypi-stream/packages/stream-pkg/left-1.0-py3-none-any.whl", this.admin).body());
		assertEquals(1, this.requestsTo("/stream-files/left-1.0-py3-none-any.whl").size(), "the file of the client that went away was cached");
	}

	@Test
	void nugetRemoteRewritesRegistrationsAndVirtualMergesThem() throws Exception {
		String up = this.upstreamUrl;
		this.serve("/nuget/index.json", "application/json", "{\"version\":\"3.0.0\",\"resources\":["
			+ "{\"@id\":\"" + up + "/flat/\",\"@type\":\"PackageBaseAddress/3.0.0\"},"
			+ "{\"@id\":\"" + up + "/reg-gz/\",\"@type\":\"RegistrationsBaseUrl/3.6.0\"},"
			+ "{\"@id\":\"" + up + "/reg-gz/\",\"@type\":\"RegistrationsBaseUrl/3.4.0\"},"
			+ "{\"@id\":\"" + up + "/query\",\"@type\":\"SearchQueryService/3.5.0\"}]}");
		this.serve("/flat/demo.lib/index.json", "application/json", "{\"versions\":[\"1.0.0\",\"2.0.0\"]}");
		byte[] package1 = nupkg("Demo.Lib", "1.0.0", "upstream package");
		this.serve("/flat/demo.lib/1.0.0/demo.lib.1.0.0.nupkg", "application/octet-stream", package1);
		this.serve("/flat/demo.lib/1.0.0/demo.lib.nuspec", "application/xml", nuspec("Demo.Lib", "1.0.0", "upstream package"));
		this.answers.put("/reg-gz/demo.lib/index.json", new Answer(200, "application/json", gzip("{\"@id\":\"" + up + "/reg-gz/demo.lib/index.json\",\"count\":1,\"items\":["
			+ "{\"@id\":\"" + up + "/reg-gz/demo.lib/page/1.0.0/2.0.0.json\",\"count\":2,\"lower\":\"1.0.0\",\"upper\":\"2.0.0\"}]}"), true, null));
		StringBuilder leaves = new StringBuilder();
		for (String version : List.of("1.0.0", "2.0.0")) {
			leaves.append(leaves.isEmpty() ? "" : ",").append("{\"@id\":\"").append(up).append("/reg-gz/demo.lib/").append(version).append(".json\",\"catalogEntry\":{\"@id\":\"").append(up)
				.append("/catalog/demo.lib.").append(version).append(".json\",\"id\":\"Demo.Lib\",\"version\":\"").append(version).append("\"},\"packageContent\":\"").append(up)
				.append("/flat/demo.lib/").append(version).append("/demo.lib.").append(version).append(".nupkg\",\"registration\":\"").append(up).append("/reg-gz/demo.lib/index.json\"}");
		}
		this.answers.put("/reg-gz/demo.lib/page/1.0.0/2.0.0.json", new Answer(200, "application/json", gzip("{\"@id\":\"" + up + "/reg-gz/demo.lib/page/1.0.0/2.0.0.json\",\"items\":[" + leaves + "]}"), true, null));
		this.serve("/query", "application/json", "{\"totalHits\":1,\"data\":[{\"id\":\"Demo.Lib\",\"version\":\"2.0.0\",\"registration\":\"" + up + "/reg-gz/demo.lib/index.json\"}]}");
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"nuget-remote\",\"type\":\"nuget\",\"remote\":{\"url\":\"" + up + "/nuget/index.json\",\"cacheEnabled\":true}}");
		String feed = this.base + "/nuget/nuget-remote";

		String serviceIndex = this.expect(200, "GET", "/nuget/nuget-remote/v3/index.json", null, null).body();
		assertTrue(serviceIndex.contains(feed + "/v3-flatcontainer/"));
		assertFalse(serviceIndex.contains("PackagePublish"), "a remote feed is read only");
		assertEquals("{\"versions\":[\"1.0.0\",\"2.0.0\"]}", this.expect(200, "GET", "/nuget/nuget-remote/v3-flatcontainer/demo.lib/index.json", this.admin, null).body());
		JsonNode index = Json.parse(this.expect(200, "GET", "/nuget/nuget-remote/v3/registration-semver2/demo.lib/index.json", this.admin, null).body());
		assertEquals(feed + "/v3/registration-semver2/demo.lib/index.json", index.get("@id").asString());
		String pageUrl = index.get("items").get(0).get("@id").asString();
		assertEquals(feed + "/v3/registration-semver2/demo.lib/page/1.0.0/2.0.0.json", pageUrl, "a referenced page of a gzip encoded registration");
		JsonNode page = Json.parse(this.expect(200, "GET", pageUrl.substring(this.base.length()), this.admin, null).body());
		assertEquals(feed + "/v3-flatcontainer/demo.lib/1.0.0/demo.lib.1.0.0.nupkg", page.get("items").get(0).get("packageContent").asString());
		assertTrue(this.expect(200, "GET", "/nuget/nuget-remote/v3-flatcontainer/demo.lib/1.0.0/demo.lib.nuspec", this.admin, null).body().contains("<id>Demo.Lib</id>"));
		// A package whose linked catalog leaf can not be read is not fetched, it would be cached without a hash check otherwise
		assertEquals(502, this.send("GET", "/nuget/nuget-remote/v3-flatcontainer/demo.lib/1.0.0/demo.lib.1.0.0.nupkg", this.admin, null).statusCode(), "the catalog leaf is missing");
		assertTrue(this.requestsTo("/flat/demo.lib/1.0.0/demo.lib.1.0.0.nupkg").isEmpty(), "the package is not requested");
		// The catalog leaves the registration links declare the hash of each package, a package that does not match it is not cached
		this.serve("/catalog/demo.lib.1.0.0.json", "application/json", "{\"packageHash\":\"" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-512").digest(package1))
			+ "\",\"packageHashAlgorithm\":\"SHA512\"}");
		this.serve("/flat/demo.lib/2.0.0/demo.lib.2.0.0.nupkg", "application/octet-stream", nupkg("Demo.Lib", "2.0.0", "tampered package"));
		this.serve("/catalog/demo.lib.2.0.0.json", "application/json", "{\"packageHash\":\"" + Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-512").digest(package1))
			+ "\",\"packageHashAlgorithm\":\"SHA512\"}");
		assertArrayEquals(package1, this.sendBytes("GET", "/nuget/nuget-remote/v3-flatcontainer/demo.lib/1.0.0/demo.lib.1.0.0.nupkg", this.admin).body());
		assertEquals(502, this.send("GET", "/nuget/nuget-remote/v3-flatcontainer/demo.lib/2.0.0/demo.lib.2.0.0.nupkg", this.admin, null).statusCode(), "a package that does not match its hash");
		assertEquals(404, this.send("GET", "/nuget/nuget-remote/v3-flatcontainer/demo.lib/3.0.0/demo.lib.3.0.0.nupkg", this.admin, null).statusCode(), "a version the flat container does not list");
		JsonNode search = Json.parse(this.expect(200, "GET", "/nuget/nuget-remote/v3/query?q=demo", this.admin, null).body());
		assertEquals(feed + "/v3/registration/demo.lib/index.json", search.get("data").get(0).get("registration").asString());
		JsonNode cached = Json.parse(this.expect(200, "GET", "/api/repositories/nuget/nuget-remote/packages/demo.lib", this.admin, null).body());
		assertEquals("1.0.0", cached.get("versions").get(0).get("version").asString());
		assertEquals(405, this.sendBytes("PUT", "/nuget/nuget-remote/v3/package", this.admin, package1).statusCode());

		// Virtual: a local member adds a version, the registrations are merged into one inlined page
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"nuget-own\",\"type\":\"nuget\"}");
		assertEquals(201, this.sendBytes("PUT", "/nuget/nuget-own/v3/package", this.admin, nupkg("Demo.Lib", "3.0.0", "local package")).statusCode());
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"nuget-all\",\"type\":\"nuget\",\"members\":[\"nuget-own\",\"nuget-remote\"]}");
		String virtualFeed = this.base + "/nuget/nuget-all";
		assertEquals("{\"versions\":[\"1.0.0\",\"2.0.0\",\"3.0.0\"]}", this.expect(200, "GET", "/nuget/nuget-all/v3-flatcontainer/demo.lib/index.json", this.admin, null).body());
		JsonNode merged = Json.parse(this.expect(200, "GET", "/nuget/nuget-all/v3/registration-semver2/demo.lib/index.json", this.admin, null).body());
		JsonNode items = merged.get("items").get(0).get("items");
		assertEquals(3, items.size(), merged.toString());
		assertEquals("3.0.0", merged.get("items").get(0).get("upper").asString());
		items.forEach(item -> assertTrue(item.get("packageContent").asString().startsWith(virtualFeed + "/v3-flatcontainer/"), item.toString()));
		assertArrayEquals(package1, this.sendBytes("GET", "/nuget/nuget-all/v3-flatcontainer/demo.lib/1.0.0/demo.lib.1.0.0.nupkg", this.admin).body());
		JsonNode virtualSearch = Json.parse(this.expect(200, "GET", "/nuget/nuget-all/v3/query?q=demo", this.admin, null).body());
		assertEquals(1, virtualSearch.get("data").size(), "a package of several members is found once");
		assertEquals("3.0.0", virtualSearch.get("data").get(0).get("version").asString(), "the result of the first member");
	}

	@Test
	void cargoRemoteFollowsTheDownloadTemplateAndRevalidatesTheIndex() throws Exception {
		byte[] crate = "crate-content".getBytes(StandardCharsets.UTF_8);
		String checksum = hex("SHA-256", crate);
		this.serve("/cargo/config.json", "application/json", "{\"dl\":\"" + this.fileHostUrl + "/dl/{crate}/{version}/{sha256-checksum}.crate\",\"api\":\"" + this.upstreamUrl + "/cargo-api\"}");
		this.answers.put("/cargo/de/mo/demo-crate", new Answer(200, "text/plain", ("{\"name\":\"demo-crate\",\"vers\":\"0.1.0\",\"deps\":[],\"cksum\":\"" + checksum + "\",\"features\":{},\"yanked\":false}\n"
			+ "{\"name\":\"demo-crate\",\"vers\":\"0.2.0\",\"deps\":[],\"cksum\":\"" + "0".repeat(64) + "\",\"features\":{},\"yanked\":false}\n").getBytes(StandardCharsets.UTF_8), false, "\"index-1\""));
		this.serve("/dl/demo-crate/0.1.0/" + checksum + ".crate", "application/octet-stream", crate);
		this.serve("/dl/demo-crate/0.2.0/" + "0".repeat(64) + ".crate", "application/octet-stream", crate);
		this.serve("/cargo-api/api/v1/crates", "application/json", "{\"crates\":[{\"name\":\"demo-crate\",\"max_version\":\"0.2.0\",\"description\":\"demo\"},{\"name\":\"other\",\"max_version\":\"1.0.0\"}],\"meta\":{\"total\":2}}");
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"cargo-remote\",\"type\":\"cargo\",\"remote\":{\"url\":\"sparse+" + this.upstreamUrl + "/cargo\",\"cacheEnabled\":true}}");
		assertEquals(this.upstreamUrl + "/cargo", Json.parse(this.expect(200, "GET", "/api/repositories/cargo/cargo-remote", this.admin, null).body()).get("remote").get("url").asString(), "the sparse+ prefix is dropped");

		JsonNode config = Json.parse(this.expect(200, "GET", "/cargo/cargo-remote/index/config.json", this.admin, null).body());
		assertEquals(this.base + "/cargo/cargo-remote/api/v1/crates", config.get("dl").asString());
		String index = this.expect(200, "GET", "/cargo/cargo-remote/index/de/mo/demo-crate", this.admin, null).body();
		assertEquals(2, index.strip().split("\n").length);
		assertEquals(200, this.send("GET", "/cargo/cargo-remote/index/de/mo/demo-crate", this.admin, null).statusCode());
		assertTrue(this.requestsTo("/cargo/de/mo/demo-crate").stream().anyMatch(request -> "\"index-1\"".equals(request.ifNoneMatch())), "an expired index is revalidated with its entity tag");

		assertArrayEquals(crate, this.sendBytes("GET", "/cargo/cargo-remote/api/v1/crates/demo-crate/0.1.0/download", this.admin).body());
		assertEquals(502, this.send("GET", "/cargo/cargo-remote/api/v1/crates/demo-crate/0.2.0/download", this.admin, null).statusCode(), "a crate that does not match the index checksum");
		assertEquals(404, this.send("GET", "/cargo/cargo-remote/api/v1/crates/demo-crate/0.3.0/download", this.admin, null).statusCode(), "a version the index does not list");
		JsonNode search = Json.parse(this.expect(200, "GET", "/cargo/cargo-remote/api/v1/crates?q=demo", this.admin, null).body());
		assertEquals(2, search.get("crates").size());
		assertEquals(405, this.send("DELETE", "/cargo/cargo-remote/api/v1/crates/demo-crate/0.1.0/yank", this.admin, null).statusCode());

		// Stale fallback: the upstream fails, the stored index is still served
		this.answers.put("/cargo/de/mo/demo-crate", new Answer(500, "text/plain", new byte[0], false, null));
		assertEquals(200, this.send("GET", "/cargo/cargo-remote/index/de/mo/demo-crate", this.admin, null).statusCode());

		// Virtual: index lines of all members, the first member wins per version
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"cargo-own\",\"type\":\"cargo\"}");
		byte[] json = "{\"name\":\"demo-crate\",\"vers\":\"0.3.0\",\"deps\":[],\"features\":{}}".getBytes(StandardCharsets.UTF_8);
		ByteBuffer body = ByteBuffer.allocate(8 + json.length + 4).order(ByteOrder.LITTLE_ENDIAN);
		body.putInt(json.length).put(json).putInt(4).put("test".getBytes(StandardCharsets.UTF_8));
		assertEquals(200, this.sendBytes("PUT", "/cargo/cargo-own/api/v1/crates/new", this.admin, body.array()).statusCode());
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"cargo-all\",\"type\":\"cargo\",\"members\":[\"cargo-own\",\"cargo-remote\"]}");
		assertEquals(3, this.expect(200, "GET", "/cargo/cargo-all/index/de/mo/demo-crate", this.admin, null).body().strip().split("\n").length);
		assertArrayEquals(crate, this.sendBytes("GET", "/cargo/cargo-all/api/v1/crates/demo-crate/0.1.0/download", this.admin).body());
		assertEquals("test", new String(this.sendBytes("GET", "/cargo/cargo-all/api/v1/crates/demo-crate/0.3.0/download", this.admin).body(), StandardCharsets.UTF_8));
		assertEquals(this.base + "/cargo/cargo-all/api/v1/crates", Json.parse(this.expect(200, "GET", "/cargo/cargo-all/config.json", this.admin, null).body()).get("dl").asString());
	}

	private HttpResponse<String> pypiUpload(String path, String name, String version, String fileName) throws IOException, InterruptedException {
		String boundary = "----lartifactory" + UUID.randomUUID();
		StringBuilder body = new StringBuilder();
		for (Map.Entry<String, String> field : Map.of(":action", "file_upload", "name", name, "version", version).entrySet()) {
			body.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"").append(field.getKey()).append("\"\r\n\r\n").append(field.getValue()).append("\r\n");
		}
		body.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"content\"; filename=\"").append(fileName).append("\"\r\nContent-Type: application/octet-stream\r\n\r\n")
			.append("sdist").append("\r\n--").append(boundary).append("--\r\n");
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + path)).POST(HttpRequest.BodyPublishers.ofString(body.toString()))
			.header("Authorization", this.admin).header("Content-Type", "multipart/form-data; boundary=" + boundary).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> expect(int status, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		HttpResponse<String> response = this.send(method, path, authorization, body);
		assertEquals(status, response.statusCode(), method + " " + path + ": " + response.body());
		return response;
	}

	private HttpResponse<String> sendHeaders(String method, String path, Map<String, String> headers) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.noBody());
		headers.forEach(builder::header);
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<InputStream> sendStream(String path) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + path)).GET().header("Authorization", this.admin).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofInputStream());
	}

	private HttpResponse<byte[]> sendBytes(String method, String path, String authorization) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.noBody()).header("Authorization", authorization).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofByteArray());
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

	/**
	 * A response of the fake upstream.<br>
	 *
	 * @param gzip Whether the body is gzip encoded and sent with {@code Content-Encoding: gzip}, as NuGet feeds send registrations
	 * @param etag The entity tag, a request with it in {@code If-None-Match} is answered with 304
	 */
	private record Answer(int status, String contentType, byte[] body, boolean gzip, String etag) {}

	/**
	 * A body the fake upstream streams slowly and without length.<br>
	 *
	 * @param sent Counted down once the whole body was sent
	 */
	private record Streamed(byte[] body, int chunk, long pauseMillis, CountDownLatch sent) {

		private Streamed(byte[] body, int chunk, long pauseMillis) {
			this(body, chunk, pauseMillis, new CountDownLatch(1));
		}
	}

	/**
	 * A request the fake upstream received.<br>
	 */
	private record Request(String host, String path, String authorization, String ifNoneMatch) {}
}
