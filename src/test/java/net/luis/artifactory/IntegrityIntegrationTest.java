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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the storage integrity check against a server with a PostgreSQL container, skipped if docker is not available.<br>
 * <p>
 *     The blobs are damaged on disk below the storage path of the server, a fake upstream on {@code localhost} serves the artifacts of a remote Maven repository
 *     and receives the webhook deliveries.
 * </p>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IntegrityIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";
	private static final String JAR = "net/example/lib/1.0.0/lib-1.0.0.jar";
	private static final byte[] UPSTREAM_JAR = "the upstream jar".getBytes(StandardCharsets.UTF_8);

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path storage;

	private final HttpClient client = HttpClient.newHttpClient();
	private final List<JsonNode> deliveries = new CopyOnWriteArrayList<>();
	private Application.Server server;
	private HttpServer upstream;
	private String base;
	private String admin;
	private String upstreamUrl;

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private static String sha256(byte[] data) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
	}

	private static Path blob(String sha256) {
		return storage.resolve("blobs").resolve(sha256.substring(0, 2)).resolve(sha256.substring(2, 4)).resolve(sha256);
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
			EnvKeys.ADMIN_PASSWORD, ADMIN_PASSWORD
		)));
		this.server = Application.start(config, new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), MailSender.disabled());
		this.base = "http://localhost:" + this.server.port();
		this.admin = basic("admin", ADMIN_PASSWORD);
		this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		this.upstream.createContext("/", this::answer);
		this.upstream.start();
		this.upstreamUrl = "http://localhost:" + this.upstream.getAddress().getPort();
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
		try (exchange) {
			String path = exchange.getRequestURI().getPath();
			byte[] body = exchange.getRequestBody().readAllBytes();
			if ("POST".equals(exchange.getRequestMethod()) && "/hook".equals(path)) {
				this.deliveries.add(Json.parse(body));
				exchange.sendResponseHeaders(204, -1);
			} else if (("/maven/" + JAR).equals(path)) {
				exchange.sendResponseHeaders(200, UPSTREAM_JAR.length);
				exchange.getResponseBody().write(UPSTREAM_JAR);
			} else {
				exchange.sendResponseHeaders(404, -1);
			}
		}
	}

	private JsonNode job() throws Exception {
		for (JsonNode job : Json.parse(this.expect(200, "GET", "/api/jobs", this.admin, null).body())) {
			if ("integrity".equals(job.get("name").asString())) {
				return job;
			}
		}
		throw new AssertionError("No integrity job");
	}

	/**
	 * Runs the integrity check and waits for the run to end.<br>
	 */
	private JsonNode run() throws Exception {
		String previous = this.job().get("lastRun").isNull() ? "" : this.job().get("lastRun").get("finishedAt").asString();
		this.expect(202, "POST", "/api/jobs/integrity/run", this.admin, null);
		for (int attempt = 0; attempt < 200; attempt++) {
			JsonNode job = this.job();
			if (job.get("runningSince").isNull() && !job.get("lastRun").isNull() && !job.get("lastRun").get("finishedAt").asString().equals(previous)) {
				assertTrue(job.get("lastRun").get("success").asBoolean(), job.toString());
				return job.get("lastRun");
			}
			Thread.sleep(100);
		}
		throw new AssertionError("The integrity check did not finish");
	}

	private JsonNode problems(String repository) throws Exception {
		return Json.parse(this.expect(200, "GET", TestRepositories.path(this.client, this.base, this.admin, repository) + "/integrity", this.admin, null).body());
	}

	private static JsonNode problem(JsonNode problems, String path) {
		for (JsonNode problem : problems) {
			if (problem.get("path").asString().equals(path)) {
				return problem;
			}
		}
		return null;
	}

	private static Set<String> keys(JsonNode settings) {
		Set<String> keys = new HashSet<>();
		settings.forEach(setting -> keys.add(setting.get("key").asString()));
		return keys;
	}

	@Test
	void webhooksSendCustomPayloads() throws Exception {
		List<JsonNode> received = new CopyOnWriteArrayList<>();
		List<String> paths = new CopyOnWriteArrayList<>();
		this.upstream.createContext("/custom-hook", exchange -> {
			try (exchange) {
				paths.add(exchange.getRequestURI().toString());
				received.add(Json.parse(exchange.getRequestBody().readAllBytes()));
				exchange.sendResponseHeaders(204, -1);
			}
		});
		String url = this.upstreamUrl + "/custom-hook";
		assertEquals(9, Json.parse(this.expect(200, "GET", "/api/webhooks/events", this.admin, null).body()).size());
		this.expect(400, "POST", "/api/webhooks", this.admin, "{\"url\":\"" + url + "\",\"payloads\":[{\"event\":\"repository.created\",\"template\":{\"a\":\"{{version}}\"}}]}");
		JsonNode webhook = Json.parse(this.expect(201, "POST", "/api/webhooks", this.admin, "{\"url\":\"" + url + "\",\"events\":[\"repository.created\"],"
			+ "\"payloads\":[{\"event\":\"repository.created\",\"path\":\"created?a=b\",\"template\":{\"content\":\"{{actor}} created {{repository}}\",\"data\":{\"types\":[\"{{type}}\"]}}}]}").body());
		String path = "/api/webhooks/" + webhook.get("id").asString();
		assertEquals("{{type}}", webhook.get("payloads").get(0).get("template").get("data").get("types").get(0).asString());

		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"hook-repo\",\"type\":\"generic\"}");
		for (int attempt = 0; attempt < 50 && received.isEmpty(); attempt++) {
			Thread.sleep(100);
		}
		assertEquals(List.of(Json.parse("{\"content\":\"admin created hook-repo\",\"data\":{\"types\":[\"generic\"]}}")), List.copyOf(received));

		assertTrue(Json.parse(this.expect(200, "POST", path + "/test?event=repository.created", this.admin, null).body()).get("success").asBoolean());
		assertEquals("alice created maven-releases", received.getLast().get("content").asString());
		assertEquals(List.of("/custom-hook/created?a=b", "/custom-hook/created?a=b"), List.copyOf(paths));
		this.expect(400, "POST", path + "/test?event=unknown", this.admin, null);

		// Payloads are kept unless they are given, and an empty list restores the standard payload
		assertEquals(1, Json.parse(this.expect(200, "PATCH", path, this.admin, "{\"active\":true}").body()).get("payloads").size());
		assertEquals(0, Json.parse(this.expect(200, "PATCH", path, this.admin, "{\"payloads\":[]}").body()).get("payloads").size());
		this.expect(204, "DELETE", path, this.admin, null);
		this.expect(204, "DELETE", "/api/repositories/generic/hook-repo", this.admin, null);
	}

	@Test
	void damagedBlobsAreReportedRepairedAndAnnounced() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"int-local\",\"type\":\"generic\"}");
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"int-other\",\"type\":\"generic\"}");
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"int-virtual\",\"type\":\"generic\",\"members\":[\"int-local\"]}");
		this.expect(201, "POST", "/api/webhooks", this.admin, "{\"url\":\"" + this.upstreamUrl + "/hook\",\"events\":[\"integrity.problem\"],\"active\":true}");
		byte[] digest = "digest content".getBytes(StandardCharsets.UTF_8);
		byte[] size = "size content".getBytes(StandardCharsets.UTF_8);
		byte[] missing = "missing content".getBytes(StandardCharsets.UTF_8);
		byte[] fine = "fine content".getBytes(StandardCharsets.UTF_8);
		this.expect(201, this.sendBytes("PUT", "/generic/int-local/digest.txt", digest));
		this.expect(201, this.sendBytes("PUT", "/generic/int-local/size.txt", size));
		this.expect(201, this.sendBytes("PUT", "/generic/int-local/missing.txt", missing));
		this.expect(201, this.sendBytes("PUT", "/generic/int-local/fine.txt", fine));
		// The same content in a repository the check is disabled for is no problem of that repository
		this.expect(201, this.sendBytes("PUT", "/generic/int-other/digest.txt", digest));

		// The repository settings of the job only appear while it is enabled, and never for virtual repositories, which store nothing
		assertFalse(keys(Json.parse(this.expect(200, "GET", "/api/repositories/generic/int-local/settings", this.admin, null).body())).contains("jobs.integrity.enabled"));
		this.expect(200, "PATCH", "/api/settings", this.admin, "{\"jobs.integrity.enabled\":true}");
		Set<String> local = keys(Json.parse(this.expect(200, "GET", "/api/repositories/generic/int-local/settings", this.admin, null).body()));
		assertTrue(local.contains("jobs.integrity.enabled"), local.toString());
		assertFalse(local.contains("integrity.repair"), "only remote repositories repair cached files");
		assertFalse(keys(Json.parse(this.expect(200, "GET", "/api/repositories/generic/int-virtual/settings", this.admin, null).body())).contains("jobs.integrity.enabled"));
		this.expect(400, "PATCH", "/api/repositories/generic/int-virtual/settings", this.admin, "{\"jobs.integrity.enabled\":true}");
		this.expect(200, "PATCH", "/api/repositories/generic/int-other/settings", this.admin, "{\"jobs.integrity.enabled\":false}");

		// The job lists the repositories it is switched on for, without a dry run, which the integrity check does not have
		Set<String> enabled = new HashSet<>();
		for (JsonNode repository : this.job().get("repositories")) {
			enabled.add(repository.get("name").asString());
			assertTrue(repository.get("dryRun").isNull(), repository.toString());
		}
		assertTrue(enabled.contains("int-local"), enabled.toString());
		assertFalse(enabled.contains("int-other"), "switched off in its settings");
		assertFalse(enabled.contains("int-virtual"), "a virtual repository is never checked");
		JsonNode before = Json.parse(this.expect(200, "GET", "/api/integrity/coverage", this.admin, null).body());
		assertEquals(enabled.size(), before.get("repositories").asInt(), before.toString());
		assertTrue(before.get("files").asLong() >= 4, before.toString());
		assertEquals(30, before.get("reverifyDays").asLong());
		this.expect(401, "GET", "/api/integrity/coverage", null, null);

		JsonNode first = this.run();
		assertTrue(first.get("summary").asString().matches("Verified [1-9]\\d* blobs .*"), first.toString());
		JsonNode covered = Json.parse(this.expect(200, "GET", "/api/integrity/coverage", this.admin, null).body());
		assertEquals(covered.get("files").asLong(), covered.get("checked").asLong(), "every file was verified by the run: " + covered);
		assertEquals(0, covered.get("problems").asLong());
		assertEquals(0, this.problems("int-local").size(), "intact blobs are no problem");

		// Damage the blobs on disk: another content of the same size, a truncated blob and a deleted blob
		Files.write(blob(sha256(digest)), "DIGEST CONTENT".getBytes(StandardCharsets.UTF_8));
		Files.write(blob(sha256(size)), "size".getBytes(StandardCharsets.UTF_8));
		Files.delete(blob(sha256(missing)));
		JsonNode skipped = this.run();
		assertTrue(skipped.get("summary").asString().startsWith("Verified 0 blobs"), "blobs verified within the reverify interval are skipped: " + skipped);

		// Every blob is due again once the interval is shorter than the time since its verification, simulated by forgetting the verifications
		this.server.services().database().from(net.luis.artifactory.database.Tables.BLOB_CHECKS).delete().where(
			net.luis.utils.io.database.Sql.isNull(net.luis.artifactory.database.Tables.BLOB_CHECK_SHA256).not()).execute();
		JsonNode second = this.run();
		assertTrue(second.get("summary").asString().contains("found 3 new problems"), second.toString());
		JsonNode problems = this.problems("int-local");
		assertEquals(3, problems.size(), problems.toString());
		assertEquals("digest", problem(problems, "digest.txt").get("kind").asString());
		assertEquals(sha256("DIGEST CONTENT".getBytes(StandardCharsets.UTF_8)), problem(problems, "digest.txt").get("actualSha256").asString());
		assertEquals("size", problem(problems, "size.txt").get("kind").asString());
		assertEquals(4, problem(problems, "size.txt").get("actualSize").asLong());
		assertEquals("missing", problem(problems, "missing.txt").get("kind").asString());
		assertFalse(problem(problems, "missing.txt").get("refetchable").asBoolean());
		assertEquals(0, this.problems("int-other").size(), "the check is disabled for the other repository");
		assertEquals(3, Json.parse(this.expect(200, "GET", "/api/integrity?repository=int-local", this.admin, null).body()).size());
		assertEquals(1, Json.parse(this.expect(200, "GET", "/api/integrity?kind=size", this.admin, null).body()).size());
		this.expect(401, "GET", "/api/integrity", null, null);
		JsonNode audit = Json.parse(this.expect(200, "GET", "/api/audit?action=integrity.problem&repository=int-local", this.admin, null).body());
		assertEquals(3, audit.size(), audit.toString());
		for (int attempt = 0; attempt < 50 && this.deliveries.size() < 3; attempt++) {
			Thread.sleep(100);
		}
		assertEquals(3, this.deliveries.size(), this.deliveries.toString());
		assertTrue(this.deliveries.stream().anyMatch(delivery -> "missing.txt".equals(delivery.get("target").asString()) && "missing".equals(delivery.get("details").get("kind").asString())));

		// A problem is announced once, a further run that confirms it does not announce it again
		this.server.services().database().from(net.luis.artifactory.database.Tables.BLOB_CHECKS).delete().where(
			net.luis.utils.io.database.Sql.isNull(net.luis.artifactory.database.Tables.BLOB_CHECK_SHA256).not()).execute();
		assertTrue(this.run().get("summary").asString().contains("found 0 new problems"));
		assertEquals(3, Json.parse(this.expect(200, "GET", "/api/audit?action=integrity.problem&repository=int-local", this.admin, null).body()).size());

		// Restoring the content and verifying it again resolves the problem, deleting a file removes it with its problem
		Files.write(blob(sha256(digest)), digest);
		JsonNode verified = Json.parse(this.expect(200, "POST", "/api/repositories/generic/int-local/integrity/repair", this.admin, "{\"path\":\"digest.txt\",\"action\":\"verify\"}").body());
		assertTrue(verified.get("problem").isNull(), verified.toString());
		this.expect(400, "POST", "/api/repositories/generic/int-local/integrity/repair", this.admin, "{\"path\":\"size.txt\",\"action\":\"refetch\"}");
		this.expect(400, "POST", "/api/repositories/generic/int-local/integrity/repair", this.admin, "{\"path\":\"size.txt\",\"action\":\"explode\"}");
		this.expect(404, "POST", "/api/repositories/generic/int-local/integrity/repair", this.admin, "{\"path\":\"nothing.txt\",\"action\":\"verify\"}");
		JsonNode deleted = Json.parse(this.expect(200, "POST", "/api/repositories/generic/int-local/integrity/repair", this.admin, "{\"path\":\"missing.txt\",\"action\":\"delete\"}").body());
		assertTrue(deleted.get("problem").isNull());
		this.expect(404, "GET", "/generic/int-local/missing.txt", this.admin, null);
		assertEquals(1, this.problems("int-local").size());
		JsonNode repairs = Json.parse(this.expect(200, "GET", "/api/audit?action=integrity.repair&repository=int-local", this.admin, null).body());
		assertEquals(2, repairs.size(), repairs.toString());

		// The list is searched by path ignoring the case, and every listed problem is repaired at once, deleting is only possible per file
		assertEquals(1, Json.parse(this.expect(200, "GET", "/api/integrity?path=SIZE", this.admin, null).body()).size());
		assertEquals(0, Json.parse(this.expect(200, "GET", "/api/integrity?path=digest", this.admin, null).body()).size());
		this.expect(400, "POST", "/api/integrity/repair?repository=int-local", this.admin, "{\"action\":\"delete\"}");
		JsonNode refetched = Json.parse(this.expect(200, "POST", "/api/integrity/repair?repository=int-local", this.admin, "{\"action\":\"refetch\"}").body());
		assertEquals(1, refetched.get("skipped").asInt(), "only cached files of remote repositories are fetched again: " + refetched);
		assertEquals(1, refetched.get("remaining").asLong());
		Files.write(blob(sha256(size)), size);
		JsonNode bulk = Json.parse(this.expect(200, "POST", "/api/integrity/repair?repository=int-local&path=size", this.admin, "{\"action\":\"verify\"}").body());
		assertEquals(1, bulk.get("repaired").asInt(), bulk.toString());
		assertEquals(0, bulk.get("remaining").asLong());
		assertEquals(0, this.problems("int-local").size());
	}

	@Test
	void deletingTheLastFileOfAVersionDeletesTheVersion() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"int-versions\",\"type\":\"maven\"}");
		this.expect(201, "PUT", "/maven/int-versions/net/example/lib/1.0/lib-1.0.jar", this.admin, "jar");
		this.expect(201, "PUT", "/maven/int-versions/net/example/lib/1.0/lib-1.0.pom", this.admin, "<project/>");
		assertEquals(1, Json.parse(this.expect(200, "GET", "/api/repositories/maven/int-versions/packages", this.admin, null).body()).size());
		this.expect(200, "POST", "/api/repositories/maven/int-versions/integrity/repair", this.admin, "{\"path\":\"net/example/lib/1.0/lib-1.0.jar\",\"action\":\"delete\"}");
		assertEquals(1, Json.parse(this.expect(200, "GET", "/api/repositories/maven/int-versions/packages", this.admin, null).body()).size(), "the version keeps its other file");
		this.expect(200, "POST", "/api/repositories/maven/int-versions/integrity/repair", this.admin, "{\"path\":\"net/example/lib/1.0/lib-1.0.pom\",\"action\":\"delete\"}");
		assertEquals(0, Json.parse(this.expect(200, "GET", "/api/repositories/maven/int-versions/packages", this.admin, null).body()).size(), "a version without files is deleted");
	}

	@Test
	void cachedFilesOfRemoteRepositoriesAreFetchedAgain() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"int-remote\",\"type\":\"maven\",\"remote\":{\"url\":\"" + this.upstreamUrl + "/maven\",\"cacheEnabled\":true}}");
		this.expect(200, "PATCH", "/api/settings", this.admin, "{\"jobs.integrity.enabled\":true}");
		assertTrue(keys(Json.parse(this.expect(200, "GET", "/api/repositories/maven/int-remote/settings", this.admin, null).body())).contains("integrity.repair"));
		assertArrayEquals(UPSTREAM_JAR, this.expect(200, "GET", "/maven/int-remote/" + JAR, this.admin, null).body().getBytes(StandardCharsets.UTF_8));

		// Without automatic repairs the damaged cached file is reported and can be fetched again by hand
		this.expect(200, "PATCH", "/api/repositories/maven/int-remote/settings", this.admin, "{\"integrity.repair\":false}");
		Files.write(blob(sha256(UPSTREAM_JAR)), "THE UPSTREAM JAR".getBytes(StandardCharsets.UTF_8));
		this.server.services().database().from(net.luis.artifactory.database.Tables.BLOB_CHECKS).delete().where(
			net.luis.utils.io.database.Sql.isNull(net.luis.artifactory.database.Tables.BLOB_CHECK_SHA256).not()).execute();
		this.run();
		JsonNode problem = problem(this.problems("int-remote"), JAR);
		assertNotNull(problem);
		assertTrue(problem.get("refetchable").asBoolean());
		JsonNode repaired = Json.parse(this.expect(200, "POST", "/api/repositories/maven/int-remote/integrity/repair", this.admin, "{\"path\":\"" + JAR + "\",\"action\":\"refetch\"}").body());
		assertTrue(repaired.get("problem").isNull(), repaired.toString());
		assertArrayEquals(UPSTREAM_JAR, Files.readAllBytes(blob(sha256(UPSTREAM_JAR))), "the blob is restored with the upstream content");

		// With automatic repairs the check fetches it again as soon as it found the damage
		this.expect(200, "PATCH", "/api/repositories/maven/int-remote/settings", this.admin, "{\"integrity.repair\":null}");
		Files.delete(blob(sha256(UPSTREAM_JAR)));
		this.server.services().database().from(net.luis.artifactory.database.Tables.BLOB_CHECKS).delete().where(
			net.luis.utils.io.database.Sql.isNull(net.luis.artifactory.database.Tables.BLOB_CHECK_SHA256).not()).execute();
		JsonNode run = this.run();
		assertTrue(run.get("summary").asString().contains("1 files were repaired"), run.toString());
		assertNull(problem(this.problems("int-remote"), JAR));
		assertArrayEquals(UPSTREAM_JAR, this.expect(200, "GET", "/maven/int-remote/" + JAR, this.admin, null).body().getBytes(StandardCharsets.UTF_8));
	}

	//region Helpers
	private HttpResponse<String> expect(int status, HttpResponse<String> response) {
		assertEquals(status, response.statusCode(), response.request().method() + " " + response.request().uri() + ": " + response.body());
		return response;
	}

	private HttpResponse<String> expect(int status, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		return this.expect(status, this.send(method, path, authorization, body));
	}

	private HttpResponse<String> sendBytes(String method, String path, byte[] body) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.ofByteArray(body)).header("Authorization", this.admin).build();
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
