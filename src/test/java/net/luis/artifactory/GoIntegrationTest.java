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
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the local, remote and virtual Go module proxies against a server with a PostgreSQL container, skipped if docker is not available.<br>
 * <p>
 *     The remote repository proxies a local repository of the same server, a second one a fake upstream on {@code localhost} that answers {@code 410},
 *     fails on purpose and serves a checksum database, so the status semantics of the protocol are covered without the public internet.
 *     The metadata time to live is 0, so every request revalidates the version lists with the upstream.
 * </p>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GoIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";
	private static final String BOB_PASSWORD = "bob-password-1234";
	private static final String MODULE = "example.com/Team/greeter";
	private static final String ESCAPED = "example.com/!team/greeter";
	private static final String PSEUDO = "v1.1.1-0.20260101120000-abcdef123456";

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path storage;

	private final HttpClient client = HttpClient.newHttpClient();
	private final Map<String, Answer> answers = new ConcurrentHashMap<>();
	private final List<String> requests = new CopyOnWriteArrayList<>();
	private Application.Server server;
	private HttpServer upstream;
	private String base;
	private String admin;
	private String upstreamUrl;

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private static byte[] moduleZip(String module, String version, Map<String, String> files) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(output)) {
			for (Map.Entry<String, String> file : files.entrySet()) {
				ZipEntry entry = new ZipEntry(module + "@" + version + "/" + file.getKey());
				// A fixed time, a zip built twice must have the same bytes even if a second passed in between
				entry.setTimeLocal(LocalDateTime.of(2026, 1, 1, 0, 0));
				zip.putNextEntry(entry);
				zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
				zip.closeEntry();
			}
		}
		return output.toByteArray();
	}

	private static byte[] greeterZip(String module, String version, String greeting) throws IOException {
		Map<String, String> files = new LinkedHashMap<>();
		files.put("go.mod", "module " + module + "\n\ngo 1.22\n");
		files.put("greeter.go", "package greeter\n\nfunc Greeting() string { return \"" + greeting + "\" }\n");
		return moduleZip(module, version, files);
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

		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-local\",\"type\":\"go\"}");
		this.expect(201, this.upload("go-local", ESCAPED, "v1.0.0", greeterZip(MODULE, "v1.0.0", "hello")));
		this.expect(201, this.upload("go-local", ESCAPED, "v1.1.0-rc.1", greeterZip(MODULE, "v1.1.0-rc.1", "rc")));
		this.expect(201, this.upload("go-local", ESCAPED, PSEUDO, greeterZip(MODULE, PSEUDO, "pseudo")));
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
		this.requests.add(path);
		Answer answer = this.answers.get(path);
		if (answer == null || answer.status() != 200) {
			exchange.sendResponseHeaders(answer == null ? 404 : answer.status(), -1);
			exchange.close();
			return;
		}
		exchange.getResponseHeaders().add("Content-Type", answer.contentType());
		exchange.sendResponseHeaders(200, answer.body().length);
		exchange.getResponseBody().write(answer.body());
		exchange.close();
	}

	@Test
	void localRepositoryServesTheProxyProtocol() throws Exception {
		String path = "/go/go-local/" + ESCAPED;
		assertEquals(401, this.send("GET", path + "/@v/list", null, null).statusCode());
		assertEquals("v1.0.0\nv1.1.0-rc.1\n", this.expect(200, "GET", path + "/@v/list", this.admin, null).body(), "pseudo-versions are not listed");
		JsonNode info = Json.parse(this.expect(200, "GET", path + "/@v/v1.0.0.info", this.admin, null).body());
		assertEquals("v1.0.0", info.get("Version").asString());
		assertTrue(info.get("Time").asString().endsWith("Z"));
		assertEquals("module " + MODULE + "\n\ngo 1.22\n", this.expect(200, "GET", path + "/@v/v1.0.0.mod", this.admin, null).body());
		assertArrayEquals(greeterZip(MODULE, "v1.0.0", "hello"), this.sendBytes("GET", path + "/@v/v1.0.0.zip", this.admin).body());
		assertEquals("v1.0.0", Json.parse(this.expect(200, "GET", path + "/@latest", this.admin, null).body()).get("Version").asString(), "a release wins over newer pre-releases");
		assertEquals(PSEUDO, Json.parse(this.expect(200, "GET", path + "/@v/" + PSEUDO + ".info", this.admin, null).body()).get("Version").asString());
		assertEquals(404, this.send("GET", "/go/go-local/example.com/team/greeter/@v/list", this.admin, null).statusCode(), "module paths are case sensitive");
		assertEquals(404, this.send("GET", "/go/go-local/example.com/Team/greeter/@v/list", this.admin, null).statusCode(), "an unescaped upper case letter");
		assertEquals(404, this.send("GET", path + "/@v/v9.0.0.info", this.admin, null).statusCode());
		assertEquals(404, this.send("GET", path + "/@v/master.info", this.admin, null).statusCode(), "a local repository resolves no queries");
		assertEquals(404, this.send("GET", "/go/go-local/sumdb/sum.golang.org/supported", this.admin, null).statusCode());

		// The version is the package, the zip, the go.mod and the info are its files
		JsonNode packages = Json.parse(this.expect(200, "GET", "/api/repositories/go/go-local/packages?q=greeter", this.admin, null).body());
		assertEquals(MODULE, packages.get(0).get("name").asString());
		assertEquals(3, packages.get(0).get("versions").size());
		JsonNode files = Json.parse(this.expect(200, "GET", "/api/repositories/go/go-local/files?prefix=" + MODULE + "/@v/v1.0.0.", this.admin, null).body());
		assertEquals(3, files.size());
	}

	@Test
	void uploadsAreValidatedAndImmutable() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-upload\",\"type\":\"go\"}");
		assertEquals(400, this.send("POST", "/api/repositories", this.admin, "{\"name\":\"go-redeploy\",\"type\":\"go\",\"allowRedeploy\":true}").statusCode());
		byte[] zip = greeterZip("example.com/up", "v1.0.0", "one");
		this.expect(201, this.upload("go-upload", "example.com/up", "v1.0.0", zip));
		this.expect(200, this.upload("go-upload", "example.com/up", "v1.0.0", zip), "the identical zip again changes nothing");
		this.expect(409, this.upload("go-upload", "example.com/up", "v1.0.0", greeterZip("example.com/up", "v1.0.0", "two")));
		this.expect(400, this.upload("go-upload", "example.com/up", "v1.1.0", greeterZip("example.com/up", "v1.0.0", "x")), "the prefix names another version");
		this.expect(400, this.upload("go-upload", "example.com/up", "v1.1.0", greeterZip("example.com/other", "v1.1.0", "x")), "the go.mod names another module");
		this.expect(400, this.upload("go-upload", "example.com/up", "v1.1", greeterZip("example.com/up", "v1.1", "x")), "not canonical");
		this.expect(400, this.upload("go-upload", "example.com/up", "v2.0.0", greeterZip("example.com/up", "v2.0.0", "x")), "v2 needs the suffix /v2");
		this.expect(400, this.upload("go-upload", "nodot/up", "v1.0.0", greeterZip("nodot/up", "v1.0.0", "x")));
		this.expect(400, this.upload("go-upload", "example.com/up", "v1.2.0", "not a zip".getBytes(StandardCharsets.UTF_8)));
		this.expect(201, this.upload("go-upload", "example.com/up/v2", "v2.0.0", greeterZip("example.com/up/v2", "v2.0.0", "two")));

		// A module from before modules has no go.mod, the info names the commit time
		byte[] legacy = moduleZip("example.com/legacy", "v2.0.0+incompatible", Map.of("legacy.go", "package legacy\n"));
		HttpResponse<String> multipart = this.multipart("/go/go-upload/example.com/legacy/@v/v2.0.0+incompatible.zip", legacy, "{\"Time\":\"2020-02-03T04:05:06Z\"}");
		assertEquals(201, multipart.statusCode(), multipart.body());
		assertEquals("module example.com/legacy\n", this.expect(200, "GET", "/go/go-upload/example.com/legacy/@v/v2.0.0+incompatible.mod", this.admin, null).body());
		assertEquals("2020-02-03T04:05:06Z", Json.parse(this.expect(200, "GET", "/go/go-upload/example.com/legacy/@v/v2.0.0+incompatible.info", this.admin, null).body()).get("Time").asString());

		// Deleting a version needs the DELETE level and removes its files
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"writer\",\"password\":\"" + BOB_PASSWORD + "\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"go-upload\",\"username\":\"writer\",\"level\":\"WRITE\"}");
		assertEquals(403, this.send("DELETE", "/go/go-upload/example.com/up/@v/v1.0.0", basic("writer", BOB_PASSWORD), null).statusCode());
		assertEquals(204, this.send("DELETE", "/go/go-upload/example.com/up/@v/v1.0.0", this.admin, null).statusCode());
		assertEquals(404, this.send("GET", "/go/go-upload/example.com/up/@v/v1.0.0.zip", this.admin, null).statusCode());
		assertEquals(404, this.send("DELETE", "/go/go-upload/example.com/up/@v/v1.0.0", this.admin, null).statusCode());
	}

	@Test
	void remoteRepositoryCachesTheFilesOfAnUpstream() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-up\",\"type\":\"go\"}");
		this.expect(201, this.upload("go-up", "example.com/cached", "v1.0.0", greeterZip("example.com/cached", "v1.0.0", "cached")));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-remote\",\"type\":\"go\",\"remote\":{\"url\":\"" + this.base + "/go/go-up\",\"cacheEnabled\":true,\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}}");
		String path = "/go/go-remote/example.com/cached";
		assertEquals("v1.0.0\n", this.expect(200, "GET", path + "/@v/list", this.admin, null).body());
		assertEquals("v1.0.0", Json.parse(this.expect(200, "GET", path + "/@latest", this.admin, null).body()).get("Version").asString());
		assertEquals("v1.0.0", Json.parse(this.expect(200, "GET", path + "/@v/v1.0.0.info", this.admin, null).body()).get("Version").asString());
		assertEquals("module example.com/cached\n\ngo 1.22\n", this.expect(200, "GET", path + "/@v/v1.0.0.mod", this.admin, null).body());
		assertArrayEquals(greeterZip("example.com/cached", "v1.0.0", "cached"), this.sendBytes("GET", path + "/@v/v1.0.0.zip", this.admin).body());
		assertEquals(404, this.send("GET", "/go/go-remote/example.com/missing/@v/list", this.admin, null).statusCode());
		assertEquals(404, this.send("GET", path + "/@v/v2.0.0.zip", this.admin, null).statusCode());
		assertEquals(405, this.upload("go-remote", "example.com/cached", "v1.1.0", greeterZip("example.com/cached", "v1.1.0", "x")).statusCode());
		JsonNode packages = Json.parse(this.expect(200, "GET", "/api/repositories/go/go-remote/packages", this.admin, null).body());
		assertEquals("example.com/cached", packages.get(0).get("name").asString(), "cached versions are listed like published ones");

		// The cached files stay once the upstream deleted the version, released versions never change
		assertEquals(204, this.send("DELETE", "/go/go-up/example.com/cached/@v/v1.0.0", this.admin, null).statusCode());
		assertArrayEquals(greeterZip("example.com/cached", "v1.0.0", "cached"), this.sendBytes("GET", path + "/@v/v1.0.0.zip", this.admin).body());
		assertEquals(200, this.send("GET", path + "/@v/v1.0.0.info", this.admin, null).statusCode());
	}

	@Test
	void remoteRepositoryPassesTheStatusOfTheUpstreamOn() throws Exception {
		this.answers.put("/example.com/gone/@v/list", new Answer(410, "text/plain", new byte[0]));
		this.answers.put("/example.com/gone/@v/v1.0.0.zip", new Answer(410, "text/plain", new byte[0]));
		this.answers.put("/example.com/flaky/@v/list", new Answer(200, "text/plain; charset=utf-8", "v1.0.0\nv1.1.0\n".getBytes(StandardCharsets.UTF_8)));
		this.answers.put("/example.com/flaky/@v/master.info", new Answer(200, "application/json", "{\"Version\":\"v1.1.1-0.20260101120000-abcdef123456\",\"Time\":\"2026-01-01T12:00:00Z\"}".getBytes(StandardCharsets.UTF_8)));
		this.answers.put("/example.com/!upper/@latest", new Answer(200, "application/json", "{\"Version\":\"v0.1.0\"}".getBytes(StandardCharsets.UTF_8)));
		this.answers.put("/sumdb/sum.golang.org/supported", new Answer(200, "text/plain", new byte[0]));
		this.answers.put("/sumdb/sum.golang.org/latest", new Answer(200, "text/plain; charset=utf-8", "go.sum database tree\n42\n".getBytes(StandardCharsets.UTF_8)));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-fake\",\"type\":\"go\",\"remote\":{\"url\":\"" + this.upstreamUrl + "\",\"cacheEnabled\":false}}");
		int closedPort;
		try (ServerSocket socket = new ServerSocket(0)) {
			closedPort = socket.getLocalPort();
		}
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-down\",\"type\":\"go\",\"remote\":{\"url\":\"http://localhost:" + closedPort + "\",\"cacheEnabled\":true}}");

		assertEquals(410, this.send("GET", "/go/go-fake/example.com/gone/@v/list", this.admin, null).statusCode(), "410 of the upstream is passed on");
		assertEquals(410, this.send("GET", "/go/go-fake/example.com/gone/@v/v1.0.0.zip", this.admin, null).statusCode());
		assertEquals(404, this.send("GET", "/go/go-fake/example.com/unknown/@v/v1.0.0.mod", this.admin, null).statusCode());
		assertEquals(502, this.send("GET", "/go/go-down/example.com/any/@v/list", this.admin, null).statusCode(), "an outage is no 404, the go command must not fall back silently");
		assertEquals(502, this.send("GET", "/go/go-down/example.com/any/@v/v1.0.0.zip", this.admin, null).statusCode());
		assertEquals("v0.1.0", Json.parse(this.expect(200, "GET", "/go/go-fake/example.com/!upper/@latest", this.admin, null).body()).get("Version").asString());
		assertTrue(this.requests.contains("/example.com/!upper/@latest"), "the module path is escaped at the upstream");
		assertEquals("v1.1.1-0.20260101120000-abcdef123456", Json.parse(this.expect(200, "GET", "/go/go-fake/example.com/flaky/@v/master.info", this.admin, null).body()).get("Version").asString(),
			"a query is resolved by the upstream");

		// Stale fallback: the upstream fails, the stored list is still served
		assertEquals("v1.0.0\nv1.1.0\n", this.expect(200, "GET", "/go/go-fake/example.com/flaky/@v/list", this.admin, null).body());
		this.answers.put("/example.com/flaky/@v/list", new Answer(500, "text/plain", new byte[0]));
		assertEquals("v1.0.0\nv1.1.0\n", this.expect(200, "GET", "/go/go-fake/example.com/flaky/@v/list", this.admin, null).body());

		// The checksum database is proxied through the upstream, an upstream without it makes the go command ask the database directly
		this.expect(200, "GET", "/go/go-fake/sumdb/sum.golang.org/supported", this.admin, null);
		assertEquals("go.sum database tree\n42\n", this.expect(200, "GET", "/go/go-fake/sumdb/sum.golang.org/latest", this.admin, null).body());
		assertEquals(404, this.send("GET", "/go/go-fake/sumdb/sum.golang.org/lookup/example.com/x@v1.0.0", this.admin, null).statusCode());
		assertEquals(404, this.send("GET", "/go/go-down/sumdb/sum.golang.org/supported", this.admin, null).statusCode());
		assertNotEquals(200, this.send("GET", "/go/go-fake/sumdb/sum.golang.org/..%2F..%2Fetc/passwd", this.admin, null).statusCode());

		// A virtual repository proxies the checksum database through its first remote member
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-sum\",\"type\":\"go\",\"members\":[\"go-local\",\"go-fake\"]}");
		this.expect(200, "GET", "/go/go-sum/sumdb/sum.golang.org/supported", this.admin, null);
	}

	@Test
	void virtualRepositoryMergesItsMembers() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-own\",\"type\":\"go\"}");
		this.expect(201, this.upload("go-own", ESCAPED, "v1.0.0", greeterZip(MODULE, "v1.0.0", "own")));
		this.expect(201, this.upload("go-own", ESCAPED, "v0.9.0", greeterZip(MODULE, "v0.9.0", "old")));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-mirror\",\"type\":\"go\",\"remote\":{\"url\":\"" + this.base + "/go/go-local\",\"cacheEnabled\":true,\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}}");
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-all\",\"type\":\"go\",\"members\":[\"go-own\",\"go-mirror\"]}");
		String path = "/go/go-all/" + ESCAPED;
		assertEquals("v0.9.0\nv1.0.0\nv1.1.0-rc.1\n", this.expect(200, "GET", path + "/@v/list", this.admin, null).body(), "the union of all members");
		assertArrayEquals(greeterZip(MODULE, "v1.0.0", "own"), this.sendBytes("GET", path + "/@v/v1.0.0.zip", this.admin).body(), "the first member wins per version");
		assertArrayEquals(greeterZip(MODULE, "v1.1.0-rc.1", "rc"), this.sendBytes("GET", path + "/@v/v1.1.0-rc.1.zip", this.admin).body());
		assertEquals("v1.0.0", Json.parse(this.expect(200, "GET", path + "/@latest", this.admin, null).body()).get("Version").asString());
		assertEquals(404, this.send("GET", "/go/go-all/example.com/missing/@v/list", this.admin, null).statusCode());
		assertEquals(405, this.upload("go-all", ESCAPED, "v1.2.0", greeterZip(MODULE, "v1.2.0", "x")).statusCode());

		// Only modules only the remote member has get its @latest
		this.expect(201, this.upload("go-local", "example.com/only-remote", PSEUDO, greeterZip("example.com/only-remote", PSEUDO, "p")));
		assertEquals("", this.expect(200, "GET", "/go/go-all/example.com/only-remote/@v/list", this.admin, null).body());
		assertEquals(PSEUDO, Json.parse(this.expect(200, "GET", "/go/go-all/example.com/only-remote/@latest", this.admin, null).body()).get("Version").asString());
	}

	@Test
	void patternsRestrictModulePaths() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"go-team\",\"type\":\"go\"}");
		this.expect(201, this.upload("go-team", "example.com/team/lib", "v1.0.0", greeterZip("example.com/team/lib", "v1.0.0", "team")));
		this.expect(201, this.upload("go-team", "example.com/secret/lib", "v1.0.0", greeterZip("example.com/secret/lib", "v1.0.0", "secret")));
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"bob\",\"password\":\"" + BOB_PASSWORD + "\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"go-team\",\"username\":\"bob\",\"pattern\":\"example.com/team/**\",\"level\":\"WRITE\"}");
		String bob = basic("bob", BOB_PASSWORD);
		this.expect(200, "GET", "/go/go-team/example.com/team/lib/@v/list", bob, null);
		// The go command only falls back to the next proxy of GOPROXY after a 404, a module bob may not read is answered like a missing one
		assertEquals(404, this.send("GET", "/go/go-team/example.com/secret/lib/@v/list", bob, null).statusCode());
		assertEquals(404, this.send("GET", "/go/go-team/example.com/secret/lib/@v/v1.0.0.zip", bob, null).statusCode());
		this.expect(201, this.upload("go-team", "example.com/team/lib/v2", "v2.0.0", greeterZip("example.com/team/lib/v2", "v2.0.0", "v2"), bob));
		assertEquals(403, this.upload("go-team", "example.com/secret/lib", "v1.1.0", greeterZip("example.com/secret/lib", "v1.1.0", "x"), bob).statusCode());
		JsonNode packages = Json.parse(this.expect(200, "GET", "/api/repositories/go/go-team/packages", bob, null).body());
		List<String> names = new ArrayList<>();
		for (JsonNode node : packages) {
			names.add(node.get("name").asString());
		}
		assertEquals(List.of("example.com/team/lib", "example.com/team/lib/v2"), names);
	}

	private HttpResponse<String> upload(String repository, String escapedModule, String version, byte[] zip) throws IOException, InterruptedException {
		return this.upload(repository, escapedModule, version, zip, this.admin);
	}

	private HttpResponse<String> upload(String repository, String escapedModule, String version, byte[] zip, String authorization) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + "/go/" + repository + "/" + escapedModule + "/@v/" + version + ".zip"))
			.PUT(HttpRequest.BodyPublishers.ofByteArray(zip)).header("Authorization", authorization).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> multipart(String path, byte[] zip, String info) throws IOException, InterruptedException {
		String boundary = "----lartifactory" + UUID.randomUUID();
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"zip\"; filename=\"module.zip\"\r\nContent-Type: application/zip\r\n\r\n").getBytes(StandardCharsets.UTF_8));
		body.write(zip);
		body.write(("\r\n--" + boundary + "\r\nContent-Disposition: form-data; name=\"info\"\r\n\r\n" + info + "\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + path)).PUT(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
			.header("Authorization", this.admin).header("Content-Type", "multipart/form-data; boundary=" + boundary).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private void expect(int status, HttpResponse<String> response) {
		assertEquals(status, response.statusCode(), response.request().method() + " " + response.request().uri() + ": " + response.body());
	}

	private void expect(int status, HttpResponse<String> response, String message) {
		assertEquals(status, response.statusCode(), message + ": " + response.body());
	}

	private HttpResponse<String> expect(int status, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		HttpResponse<String> response = this.send(method, path, authorization, body);
		assertEquals(status, response.statusCode(), method + " " + path + ": " + response.body());
		return response;
	}

	private HttpResponse<byte[]> sendBytes(String method, String path, String authorization) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.noBody()).header("Authorization", authorization).build();
		HttpResponse<byte[]> response = this.client.send(request, HttpResponse.BodyHandlers.ofByteArray());
		assertEquals(200, response.statusCode(), method + " " + path);
		return response;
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
	 */
	private record Answer(int status, String contentType, byte[] body) {}
}
