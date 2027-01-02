package net.luis.artifactory;

import net.luis.artifactory.config.*;
import net.luis.artifactory.database.DatabaseProvider;
import net.luis.artifactory.database.Migrations;
import net.luis.artifactory.database.Tables;
import net.luis.artifactory.database.entity.GrantEntity;
import net.luis.artifactory.database.entity.PermissionEntity;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.util.Json;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.audit.SqlAuditUserProvider;
import net.luis.utils.io.database.migration.SqlMigrationRunner;
import net.luis.utils.io.database.table.SqlTable;
import net.luis.utils.util.Version;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks groups and grants restricted to patterns against a server with a PostgreSQL container, skipped if docker is not available.<br>
 * The user {@code bob} has grants restricted to patterns in a repository of every type, so every test checks
 * what bob may read, write and delete and that nothing else leaks into lists, searches, counts and generated indexes.<br>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PermissionIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";
	private static final String BOB_PASSWORD = "bob-password-123";
	private static final String ALICE_PASSWORD = "alice-password-12";
	private static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path storage;

	private final HttpClient client = HttpClient.newHttpClient();
	private Application.Server server;
	private String base;
	private String admin;
	private String bob;
	private String alice;

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private static String sha256(byte[] data) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
	}

	private static String npmPublishBody(String name, String version) {
		String data = Base64.getEncoder().encodeToString(new byte[16]);
		return "{\"name\":\"" + name + "\",\"versions\":{\"" + version + "\":{\"name\":\"" + name + "\",\"version\":\"" + version + "\"}}," +
			"\"dist-tags\":{\"latest\":\"" + version + "\"},\"_attachments\":{\"" + name + "-" + version + ".tgz\":{\"data\":\"" + data + "\",\"length\":16}}}";
	}

	private static byte[] nupkg(String id, String version) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(output)) {
			zip.putNextEntry(new ZipEntry(id.toLowerCase(Locale.ROOT) + ".nuspec"));
			zip.write(("<?xml version=\"1.0\"?><package xmlns=\"http://schemas.microsoft.com/packaging/2013/05/nuspec.xsd\"><metadata><id>" + id + "</id><version>" + version
				+ "</version><authors>tests</authors><description>" + id + " package</description></metadata></package>").getBytes(StandardCharsets.UTF_8));
			zip.closeEntry();
		}
		return output.toByteArray();
	}

	private static byte[] tarEntry(String name, byte[] content) {
		byte[] header = new byte[512];
		byte[] nameBytes = name.getBytes(StandardCharsets.US_ASCII);
		System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
		byte[] size = String.format("%011o", content.length).getBytes(StandardCharsets.US_ASCII);
		System.arraycopy(size, 0, header, 124, size.length);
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

	private static byte[] deb(String name) throws IOException {
		String control = "Package: " + name + "\nVersion: 1.0-1\nArchitecture: amd64\nMaintainer: Tests <tests@example.com>\nDescription: Test package\n";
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
		deb.writeBytes(arMember("data.tar.gz", new byte[] { 1, 2, 3 }));
		return deb.toByteArray();
	}

	private static List<String> texts(JsonNode array, String field) {
		List<String> result = new ArrayList<>();
		array.forEach(entry -> result.add(field == null ? entry.asString() : entry.get(field).asString()));
		return result;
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
		this.bob = basic("bob", BOB_PASSWORD);
		this.alice = basic("alice", ALICE_PASSWORD);

		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"bob\",\"password\":\"" + BOB_PASSWORD + "\"}");
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"alice\",\"password\":\"" + ALICE_PASSWORD + "\"}");
		for (String type : List.of("generic", "maven", "npm", "pypi", "nuget", "cargo", "oci", "debian")) {
			this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"" + type + "-repo\",\"type\":\"" + type + "\"}");
		}
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"public-repo\",\"type\":\"generic\",\"publicRead\":true}");
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"maven-virtual\",\"type\":\"maven\",\"members\":[\"maven-repo\"]}");

		// Content of every repository, one part bob may access and one part he may not
		for (String path : List.of("team-a/file.txt", "team-a/sub/nested.txt", "team-b/secret.txt")) {
			this.expect(201, "PUT", "/generic/generic-repo/" + path, this.admin, "content of " + path);
		}
		for (String path : List.of("com/example/lib/1.0/lib-1.0.jar", "com/example/lib/2.0/lib-2.0.jar", "com/secret/hidden/1.0/hidden-1.0.jar")) {
			this.expect(201, "PUT", "/maven/maven-repo/" + path, this.admin, "jar");
		}
		this.expect(201, "PUT", "/npm/npm-repo/@team%2fapp", this.admin, npmPublishBody("@team/app", "1.0.0"));
		this.expect(201, "PUT", "/npm/npm-repo/@secret%2fhidden", this.admin, npmPublishBody("@secret/hidden", "1.0.0"));
		this.expect(200, this.pypiUpload(this.admin, "acme-tools", "acme_tools-1.0.tar.gz").statusCode());
		this.expect(200, this.pypiUpload(this.admin, "hidden-tool", "hidden_tool-1.0.tar.gz").statusCode());
		this.expect(201, this.sendBytes("PUT", "/nuget/nuget-repo/v3/package", this.admin, "application/octet-stream", nupkg("Acme.Core", "1.0.0")).statusCode());
		this.expect(201, this.sendBytes("PUT", "/nuget/nuget-repo/v3/package", this.admin, "application/octet-stream", nupkg("Secret.Lib", "1.0.0")).statusCode());
		this.expect(200, this.cargoPublish(this.admin, "acme-crate").statusCode());
		this.expect(200, this.cargoPublish(this.admin, "hidden-crate").statusCode());
		this.pushImage("team/app", "team-layer");
		this.pushImage("secret/app", "secret-layer");
		this.expect(201, this.sendBytes("PUT", "/debian/debian-repo/pool/stable/main/libacme.deb", this.admin, null, deb("libacme")).statusCode());
		this.expect(201, this.sendBytes("PUT", "/debian/debian-repo/pool/stable/main/hidden.deb", this.admin, null, deb("hidden")).statusCode());

		this.grant("{\"repository\":\"generic-repo\",\"username\":\"bob\",\"pattern\":\"team-a/**\",\"level\":\"DELETE\"}");
		this.grant("{\"repository\":\"maven-repo\",\"username\":\"bob\",\"pattern\":\"com.example\",\"level\":\"WRITE\"}");
		this.grant("{\"repository\":\"maven-virtual\",\"username\":\"bob\",\"level\":\"READ\"}");
		this.grant("{\"repository\":\"npm-repo\",\"username\":\"bob\",\"pattern\":\"@team/*\",\"level\":\"WRITE\"}");
		this.grant("{\"repository\":\"pypi-repo\",\"username\":\"bob\",\"pattern\":\"Acme_*\",\"level\":\"WRITE\"}");
		this.grant("{\"repository\":\"nuget-repo\",\"username\":\"bob\",\"pattern\":\"Acme.*\",\"level\":\"WRITE\"}");
		this.grant("{\"repository\":\"cargo-repo\",\"username\":\"bob\",\"pattern\":\"acme_*\",\"level\":\"WRITE\"}");
		this.grant("{\"repository\":\"oci-repo\",\"username\":\"bob\",\"pattern\":\"team/*\",\"level\":\"WRITE\"}");
		this.grant("{\"repository\":\"debian-repo\",\"username\":\"bob\",\"pattern\":\"libacme*\",\"level\":\"WRITE\"}");
		this.grant("{\"repository\":\"public-repo\",\"username\":\"bob\",\"pattern\":\"team/**\",\"level\":\"WRITE\"}");
	}

	@AfterAll
	void stop() {
		if (this.server != null) {
			this.server.stop();
		}
	}

	private void grant(String body) throws Exception {
		this.expect(200, "PUT", "/api/permissions", this.admin, body);
	}

	private void pushImage(String image, String content) throws Exception {
		byte[] layer = content.getBytes(StandardCharsets.UTF_8);
		byte[] config = ("{\"image\":\"" + image + "\"}").getBytes(StandardCharsets.UTF_8);
		this.expect(201, this.sendBytes("POST", "/v2/oci-repo/" + image + "/blobs/uploads/?digest=" + sha256(layer), this.admin, null, layer).statusCode());
		this.expect(201, this.sendBytes("POST", "/v2/oci-repo/" + image + "/blobs/uploads/?digest=" + sha256(config), this.admin, null, config).statusCode());
		this.expect(201, this.sendBytes("PUT", "/v2/oci-repo/" + image + "/manifests/1.0", this.admin, MANIFEST_TYPE, this.manifest(layer, config)).statusCode());
	}

	private byte[] manifest(byte[] layer, byte[] config) throws Exception {
		return ("{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + sha256(config) + "\",\"size\":" + config.length + "}," +
			"\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar\",\"digest\":\"" + sha256(layer) + "\",\"size\":" + layer.length + "}]}").getBytes(StandardCharsets.UTF_8);
	}

	private HttpResponse<String> cargoPublish(String authorization, String name) throws IOException, InterruptedException {
		byte[] json = ("{\"name\":\"" + name + "\",\"vers\":\"0.1.0\",\"deps\":[],\"features\":{}}").getBytes(StandardCharsets.UTF_8);
		byte[] crate = new byte[16];
		ByteBuffer body = ByteBuffer.allocate(8 + json.length + crate.length).order(ByteOrder.LITTLE_ENDIAN);
		body.putInt(json.length).put(json).putInt(crate.length).put(crate);
		return this.sendBytes("PUT", "/cargo/cargo-repo/api/v1/crates/new", authorization, null, body.array());
	}

	private HttpResponse<String> pypiUpload(String authorization, String name, String fileName) throws IOException, InterruptedException {
		String boundary = "----lartifactory" + UUID.randomUUID();
		StringBuilder body = new StringBuilder();
		for (Map.Entry<String, String> field : Map.of(":action", "file_upload", "name", name, "version", "1.0").entrySet()) {
			body.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"").append(field.getKey()).append("\"\r\n\r\n").append(field.getValue()).append("\r\n");
		}
		body.append("--").append(boundary).append("\r\nContent-Disposition: form-data; name=\"content\"; filename=\"").append(fileName).append("\"\r\nContent-Type: application/octet-stream\r\n\r\n")
			.append("sdist").append("\r\n--").append(boundary).append("--\r\n");
		return this.sendBytes("POST", "/pypi/pypi-repo/", authorization, "multipart/form-data; boundary=" + boundary, body.toString().getBytes(StandardCharsets.UTF_8));
	}

	private void expect(int status, int actual) {
		assertEquals(status, actual);
	}

	private HttpResponse<String> expect(int status, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		HttpResponse<String> response = this.send(method, path, authorization, body);
		assertEquals(status, response.statusCode(), method + " " + path + ": " + response.body());
		return response;
	}

	private int status(String method, String path, String authorization) throws IOException, InterruptedException {
		return this.send(method, path, authorization, null).statusCode();
	}

	private JsonNode json(String path, String authorization) throws IOException, InterruptedException {
		return Json.parse(this.expect(200, "GET", path, authorization, null).body());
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

	private HttpResponse<String> sendBytes(String method, String path, String authorization, String contentType, byte[] body) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.ofByteArray(body)).header("Authorization", authorization);
		if (contentType != null) {
			builder.header("Content-Type", contentType);
		}
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	@Test
	void groupsAreManagedAndAudited() throws Exception {
		HttpResponse<String> created = this.expect(201, "POST", "/api/groups", this.admin, "{\"name\":\"builders\",\"description\":\"CI builders\",\"members\":[\"alice\"]}");
		assertEquals(List.of("alice"), texts(Json.parse(created.body()).get("members"), null));
		this.expect(409, "POST", "/api/groups", this.admin, "{\"name\":\"Builders\"}");
		this.expect(400, "POST", "/api/groups", this.admin, "{\"name\":\"group:x\"}");
		this.expect(404, "POST", "/api/groups", this.admin, "{\"name\":\"ghosts\",\"members\":[\"nobody\"]}");
		this.expect(403, "GET", "/api/groups", this.bob, null);

		// A rename moves the members and the grants
		this.grant("{\"repository\":\"generic-repo\",\"group\":\"builders\",\"level\":\"READ\"}");
		JsonNode renamed = Json.parse(this.expect(200, "PATCH", "/api/groups/builders", this.admin, "{\"name\":\"ci\",\"description\":\"\"}").body());
		assertEquals("ci", renamed.get("name").asString());
		assertTrue(renamed.get("description").isNull());
		assertEquals(List.of("alice"), texts(renamed.get("members"), null));
		this.expect(404, "GET", "/api/groups/builders", this.admin, null);
		JsonNode grants = this.json("/api/permissions?group=ci", this.admin);
		assertEquals(1, grants.size());
		assertEquals("generic/generic-repo", grants.get(0).get("repository").asString());
		assertTrue(grants.get(0).get("username").isNull());

		this.expect(200, "PUT", "/api/groups/ci/members/bob", this.admin, null);
		this.expect(404, "PUT", "/api/groups/ci/members/nobody", this.admin, null);
		JsonNode users = this.json("/api/users", this.admin);
		for (JsonNode user : users) {
			if (List.of("alice", "bob").contains(user.get("username").asString())) {
				assertEquals(List.of("ci"), texts(user.get("groups"), null), user.toString());
			}
		}
		this.expect(200, "DELETE", "/api/groups/ci/members/bob", this.admin, null);
		this.expect(404, "DELETE", "/api/groups/ci/members/bob", this.admin, null);

		this.expect(204, "DELETE", "/api/groups/ci", this.admin, null);
		assertEquals(0, this.json("/api/permissions?group=ci", this.admin).size(), "the grants of a group are deleted with it");

		List<String> actions = texts(this.json("/api/audit?limit=500", this.admin), "action");
		for (String action : List.of("group.create", "group.update", "group.member.add", "group.member.remove", "group.delete")) {
			assertTrue(actions.contains(action), action);
		}
		JsonNode audit = this.json("/api/audit?action=permission.set&limit=500", this.admin);
		assertTrue(texts(audit, "target").contains("group:builders"), audit.toString());
	}

	@Test
	void effectiveLevelIsTheHighestOfUserAndGroupGrants() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"shared\",\"type\":\"generic\"}");
		this.expect(201, "POST", "/api/groups", this.admin, "{\"name\":\"writers\",\"members\":[\"alice\"]}");
		this.grant("{\"repository\":\"shared\",\"username\":\"alice\",\"level\":\"READ\"}");
		this.grant("{\"repository\":\"*\",\"group\":\"writers\",\"level\":\"WRITE\"}");

		this.expect(201, "PUT", "/generic/shared/alice.txt", this.alice, "alice");
		this.expect(403, "DELETE", "/generic/shared/alice.txt", this.alice, null);
		assertEquals("WRITE", this.json("/api/repositories/generic/shared", this.alice).get("access").asString());

		// The access page shows where the level comes from
		JsonNode access = this.json("/api/users/alice/access", this.admin);
		assertEquals(List.of("writers"), texts(access.get("groups"), null));
		JsonNode shared = null;
		for (JsonNode repository : access.get("repositories")) {
			if ("generic/shared".equals(repository.get("repository").asString())) {
				shared = repository;
			}
		}
		assertNotNull(shared, access.toString());
		assertEquals("WRITE", shared.get("level").asString());
		assertEquals(2, shared.get("grants").size());
		assertTrue(shared.get("grants").toString().contains("\"group\":\"writers\""), shared.toString());

		// A token caps the level of the group as well
		String token = Json.parse(this.expect(201, "POST", "/api/tokens", this.alice, "{\"name\":\"read\",\"level\":\"READ\"}").body()).get("token").asString();
		this.expect(403, "PUT", "/generic/shared/token.txt", "Bearer " + token, "token");
		this.expect(200, "GET", "/generic/shared/alice.txt", "Bearer " + token, null);

		// A group never grants administration
		this.expect(403, "GET", "/api/users", this.alice, null);
		this.expect(200, "DELETE", "/api/groups/writers/members/alice", this.admin, null);
		this.expect(403, "PUT", "/generic/shared/later.txt", this.alice, "later");
		this.expect(204, "DELETE", "/api/groups/writers", this.admin, null);
		this.expect(204, "DELETE", "/api/repositories/generic/shared", this.admin, null);
		assertEquals(0, this.json("/api/permissions?repository=shared", this.admin).size(), "the grants of a repository are deleted with it");
	}

	@Test
	void patternsAreValidated() throws Exception {
		this.expect(400, "PUT", "/api/permissions", this.admin, "{\"repository\":\"generic-repo\",\"username\":\"bob\",\"pattern\":\"/absolute\",\"level\":\"READ\"}");
		this.expect(400, "PUT", "/api/permissions", this.admin, "{\"repository\":\"generic-repo\",\"username\":\"bob\",\"group\":\"x\",\"level\":\"READ\"}");
		this.expect(404, "PUT", "/api/permissions", this.admin, "{\"repository\":\"generic-repo\",\"group\":\"missing\",\"level\":\"READ\"}");
		// Grants with different patterns are separate grants, revoking one keeps the others
		this.grant("{\"repository\":\"generic-repo\",\"username\":\"alice\",\"pattern\":\"a/**\",\"level\":\"READ\"}");
		this.grant("{\"repository\":\"generic-repo\",\"username\":\"alice\",\"pattern\":\"b/**\",\"level\":\"READ\"}");
		assertEquals(2, this.json("/api/permissions?repository=generic-repo&username=alice", this.admin).size());
		this.expect(404, "DELETE", "/api/permissions?repository=generic-repo&username=alice", this.admin, null);
		this.expect(204, "DELETE", "/api/permissions?repository=generic-repo&username=alice&pattern=a/**", this.admin, null);
		JsonNode left = this.json("/api/permissions?repository=generic-repo&username=alice", this.admin);
		assertEquals(1, left.size());
		assertEquals("b/**", left.get(0).get("pattern").asString());
		this.expect(204, "DELETE", "/api/permissions?repository=generic-repo&username=alice&pattern=b/**", this.admin, null);
	}

	@Test
	void genericPatternsRestrictPathsListingsAndCounts() throws Exception {
		this.expect(200, "GET", "/generic/generic-repo/team-a/file.txt", this.bob, null);
		this.expect(403, "GET", "/generic/generic-repo/team-b/secret.txt", this.bob, null);
		this.expect(403, "GET", "/generic/generic-repo/team-b/missing.txt", this.bob, null);
		this.expect(403, "GET", "/generic/generic-repo/team-a/file.txt", basic("alice", ALICE_PASSWORD), null);
		this.expect(201, "PUT", "/generic/generic-repo/team-a/new.txt", this.bob, "new");
		this.expect(403, "PUT", "/generic/generic-repo/team-b/new.txt", this.bob, "new");

		String listing = this.expect(200, "GET", "/generic/generic-repo/", this.bob, null).body();
		assertTrue(listing.contains("team-a/"), listing);
		assertFalse(listing.contains("team-b"), listing);
		JsonNode tree = this.json("/api/repositories/generic/generic-repo/tree", this.bob);
		assertEquals(List.of("team-a"), texts(tree.get("folders"), null));
		HttpResponse<String> files = this.expect(200, "GET", "/api/repositories/generic/generic-repo/files", this.bob, null);
		assertFalse(files.body().contains("team-b"), files.body());
		assertEquals("3", files.headers().firstValue("X-Total-Count").orElse(null));
		HttpResponse<String> all = this.expect(200, "GET", "/api/files?repository=generic-repo&limit=2&sort=path&dir=asc", this.bob, null);
		assertEquals("3", all.headers().firstValue("X-Total-Count").orElse(null));
		assertEquals(List.of("team-a/file.txt", "team-a/new.txt"), texts(Json.parse(all.body()), "path"));
		JsonNode summary = this.json("/api/summary?repository=generic-repo", this.bob).get("repositories").get(0);
		assertEquals(3, summary.get("files").asLong(), summary.toString());

		JsonNode repository = this.json("/api/repositories/generic/generic-repo", this.bob);
		assertEquals("DELETE", repository.get("access").asString());
		assertTrue(repository.get("restricted").asBoolean());

		// A folder delete removes the files bob may delete, a file of another team is not even revealed
		this.expect(201, "PUT", "/generic/generic-repo/team-a/delete/me.txt", this.bob, "me");
		this.expect(204, "DELETE", "/generic/generic-repo/team-a/delete", this.bob, null);
		this.expect(404, "GET", "/generic/generic-repo/team-a/delete/me.txt", this.admin, null);
		this.expect(403, "DELETE", "/generic/generic-repo/team-b/secret.txt", this.bob, null);
		this.expect(403, "DELETE", "/generic/generic-repo/team-b", this.bob, null);
		this.expect(200, "GET", "/generic/generic-repo/team-b/secret.txt", this.admin, null);
	}

	@Test
	void downloadTicketsRespectPatterns() throws Exception {
		String allowed = Json.parse(this.expect(201, "POST", "/api/downloads", this.bob, "{\"path\":\"/generic/generic-repo/team-a/file.txt\"}").body()).get("url").asString();
		this.expect(200, "GET", allowed, null, null);
		String denied = Json.parse(this.expect(201, "POST", "/api/downloads", this.bob, "{\"path\":\"/generic/generic-repo/team-b/secret.txt\"}").body()).get("url").asString();
		this.expect(403, "GET", denied, null, null);
	}

	@Test
	void publicRepositoriesStayReadableAndRestrictWrites() throws Exception {
		this.expect(201, "PUT", "/generic/public-repo/other/file.txt", this.admin, "other");
		this.expect(200, "GET", "/generic/public-repo/other/file.txt", null, null);
		this.expect(200, "GET", "/generic/public-repo/other/file.txt", this.bob, null);
		this.expect(201, "PUT", "/generic/public-repo/team/file.txt", this.bob, "team");
		this.expect(403, "PUT", "/generic/public-repo/other/bob.txt", this.bob, "bob");
		this.expect(401, "PUT", "/generic/public-repo/team/anonymous.txt", null, "anonymous");
	}

	@Test
	void mavenPatternsRestrictPathsMetadataAndVirtualRepositories() throws Exception {
		this.expect(200, "GET", "/maven/maven-repo/com/example/lib/1.0/lib-1.0.jar", this.bob, null);
		this.expect(200, "GET", "/maven/maven-repo/com/example/lib/1.0/lib-1.0.jar.sha1", this.bob, null);
		this.expect(403, "GET", "/maven/maven-repo/com/secret/hidden/1.0/hidden-1.0.jar", this.bob, null);
		this.expect(403, "GET", "/maven/maven-repo/com/secret/hidden/maven-metadata.xml", this.bob, null);
		String metadata = this.expect(200, "GET", "/maven/maven-repo/com/example/lib/maven-metadata.xml", this.bob, null).body();
		assertTrue(metadata.contains("<version>1.0</version>") && metadata.contains("<version>2.0</version>"), metadata);
		this.expect(201, "PUT", "/maven/maven-repo/com/example/lib/3.0/lib-3.0.jar", this.bob, "jar");
		this.expect(403, "PUT", "/maven/maven-repo/com/secret/hidden/2.0/hidden-2.0.jar", this.bob, "jar");
		String root = this.expect(200, "GET", "/maven/maven-repo/com/", this.bob, null).body();
		assertTrue(root.contains("example/") && !root.contains("secret"), root);

		HttpResponse<String> packages = this.expect(200, "GET", "/api/repositories/maven/maven-repo/packages", this.bob, null);
		assertEquals("1", packages.headers().firstValue("X-Total-Count").orElse(null));
		assertEquals(List.of("com.example:lib"), texts(Json.parse(packages.body()), "name"));
		this.expect(404, "GET", "/api/repositories/maven/maven-repo/packages/com.secret:hidden", this.bob, null);
		assertEquals(0, this.json("/api/search?q=hidden", this.bob).size());

		// A virtual repository readable as a whole only serves the readable part of its member
		this.expect(200, "GET", "/maven/maven-virtual/com/example/lib/1.0/lib-1.0.jar", this.bob, null);
		this.expect(404, "GET", "/maven/maven-virtual/com/secret/hidden/1.0/hidden-1.0.jar", this.bob, null);
		this.expect(404, "GET", "/maven/maven-virtual/com/secret/hidden/maven-metadata.xml", this.bob, null);
		String virtual = this.expect(200, "GET", "/maven/maven-virtual/com/", this.bob, null).body();
		assertTrue(virtual.contains("example/") && !virtual.contains("secret"), virtual);

		// Generated metadata only lists the versions of the readable files
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"vera\",\"password\":\"vera-password-123\"}");
		String vera = basic("vera", "vera-password-123");
		this.grant("{\"repository\":\"maven-repo\",\"username\":\"vera\",\"pattern\":\"com/example/lib/1.*/**\",\"level\":\"READ\"}");
		this.grant("{\"repository\":\"maven-repo\",\"username\":\"vera\",\"pattern\":\"com/example/lib/maven-metadata.xml\",\"level\":\"READ\"}");
		String filtered = this.expect(200, "GET", "/maven/maven-repo/com/example/lib/maven-metadata.xml", vera, null).body();
		assertTrue(filtered.contains("<version>1.0</version>"), filtered);
		assertFalse(filtered.contains("<version>2.0</version>"), filtered);
		this.expect(403, "GET", "/maven/maven-repo/com/example/lib/2.0/lib-2.0.jar", vera, null);
		JsonNode versions = this.json("/api/repositories/maven/maven-repo/packages/com.example:lib", vera).get("versions");
		assertEquals(List.of("1.0"), texts(versions, "version"));
	}

	@Test
	void npmPatternsRestrictPackumentsSearchAndPublishing() throws Exception {
		this.expect(200, "GET", "/npm/npm-repo/@team%2fapp", this.bob, null);
		this.expect(403, "GET", "/npm/npm-repo/@secret%2fhidden", this.bob, null);
		this.expect(403, "GET", "/npm/npm-repo/@secret%2fhidden/-/hidden-1.0.0.tgz", this.bob, null);
		this.expect(200, "GET", "/npm/npm-repo/@team%2fapp/-/app-1.0.0.tgz", this.bob, null);
		JsonNode search = this.json("/npm/npm-repo/-/v1/search?text=", this.bob);
		assertEquals(1, search.get("total").asInt(), search.toString());
		assertFalse(search.toString().contains("@secret"), search.toString());
		this.expect(201, "PUT", "/npm/npm-repo/@team%2fnew", this.bob, npmPublishBody("@team/new", "1.0.0"));
		this.expect(403, "PUT", "/npm/npm-repo/@secret%2fnew", this.bob, npmPublishBody("@secret/new", "1.0.0"));
		this.expect(403, "PUT", "/npm/npm-repo/-/package/@secret%2fhidden/dist-tags/beta", this.bob, "\"1.0.0\"");
		this.expect(403, "DELETE", "/npm/npm-repo/@team%2fnew/-rev/1", this.bob, null);

		HttpResponse<String> packages = this.expect(200, "GET", "/api/repositories/npm/npm-repo/packages", this.bob, null);
		assertEquals("2", packages.headers().firstValue("X-Total-Count").orElse(null));
		assertFalse(packages.body().contains("@secret"), packages.body());
		HttpResponse<String> all = this.expect(200, "GET", "/api/packages?type=npm", this.bob, null);
		assertEquals("2", all.headers().firstValue("X-Total-Count").orElse(null));
		JsonNode summary = this.json("/api/summary?repository=npm-repo", this.bob);
		assertEquals(2, summary.get("repositories").get(0).get("packages").asLong(), summary.toString());
		assertFalse(summary.get("recent").toString().contains("@secret"), summary.toString());
		this.expect(403, "DELETE", "/api/repositories/npm/npm-repo/packages?package=@team/new", this.bob, null);
		// With the delete level on the scope a package outside of it looks like a missing one
		this.grant("{\"repository\":\"npm-repo\",\"username\":\"bob\",\"pattern\":\"@team/new\",\"level\":\"DELETE\"}");
		this.expect(404, "DELETE", "/api/repositories/npm/npm-repo/packages?package=@secret/hidden", this.bob, null);
		this.expect(403, "DELETE", "/api/repositories/npm/npm-repo/packages?package=@team/app", this.bob, null);
		this.expect(204, "DELETE", "/api/repositories/npm/npm-repo/packages?package=@team/new", this.bob, null);
		this.expect(204, "DELETE", "/api/permissions?repository=npm-repo&username=bob&pattern=@team/new", this.admin, null);
	}

	@Test
	void pypiPatternsRestrictTheSimpleIndexAndUploads() throws Exception {
		String index = this.expect(200, "GET", "/pypi/pypi-repo/simple/", this.bob, null).body();
		assertTrue(index.contains("acme-tools"), index);
		assertFalse(index.contains("hidden-tool"), index);
		this.expect(200, "GET", "/pypi/pypi-repo/simple/acme-tools/", this.bob, null);
		this.expect(403, "GET", "/pypi/pypi-repo/simple/hidden-tool/", this.bob, null);
		this.expect(403, "GET", "/pypi/pypi-repo/pypi/hidden-tool/json", this.bob, null);
		this.expect(200, "GET", "/pypi/pypi-repo/packages/acme_tools-1.0.tar.gz", this.bob, null);
		this.expect(404, "GET", "/pypi/pypi-repo/packages/hidden_tool-1.0.tar.gz", this.bob, null);
		assertEquals(200, this.pypiUpload(this.bob, "acme.extra", "acme_extra-1.0.tar.gz").statusCode());
		assertEquals(403, this.pypiUpload(this.bob, "hidden-extra", "hidden_extra-1.0.tar.gz").statusCode());
	}

	@Test
	void nugetPatternsRestrictSearchAndFeeds() throws Exception {
		JsonNode search = this.json("/nuget/nuget-repo/v3/query?q=", this.bob);
		assertEquals(1, search.get("totalHits").asInt(), search.toString());
		assertEquals("Acme.Core", search.get("data").get(0).get("id").asString());
		JsonNode autocomplete = this.json("/nuget/nuget-repo/v3/autocomplete?q=", this.bob);
		assertEquals(List.of("Acme.Core"), texts(autocomplete.get("data"), null));
		this.expect(200, "GET", "/nuget/nuget-repo/v3-flatcontainer/acme.core/index.json", this.bob, null);
		this.expect(403, "GET", "/nuget/nuget-repo/v3-flatcontainer/secret.lib/index.json", this.bob, null);
		this.expect(403, "GET", "/nuget/nuget-repo/v3/registration/secret.lib/index.json", this.bob, null);
		this.expect(403, "GET", "/nuget/nuget-repo/v3-flatcontainer/secret.lib/1.0.0/secret.lib.1.0.0.nupkg", this.bob, null);
		this.expect(201, this.sendBytes("PUT", "/nuget/nuget-repo/v3/package", this.bob, "application/octet-stream", nupkg("Acme.Extra", "1.0.0")).statusCode());
		this.expect(403, this.sendBytes("PUT", "/nuget/nuget-repo/v3/package", this.bob, "application/octet-stream", nupkg("Secret.Extra", "1.0.0")).statusCode());
		this.expect(403, this.send("DELETE", "/nuget/nuget-repo/v3/package/Secret.Lib/1.0.0", this.bob, null).statusCode());
	}

	@Test
	void cargoPatternsRestrictTheIndexSearchAndPublishing() throws Exception {
		this.expect(200, "GET", "/cargo/cargo-repo/index/config.json", this.bob, null);
		this.expect(200, "GET", "/cargo/cargo-repo/index/ac/me/acme-crate", this.bob, null);
		this.expect(403, "GET", "/cargo/cargo-repo/index/hi/dd/hidden-crate", this.bob, null);
		this.expect(403, "GET", "/cargo/cargo-repo/api/v1/crates/hidden-crate/0.1.0/download", this.bob, null);
		JsonNode search = this.json("/cargo/cargo-repo/api/v1/crates?q=crate", this.bob);
		assertEquals(1, search.get("meta").get("total").asInt(), search.toString());
		assertEquals(200, this.cargoPublish(this.bob, "acme-new").statusCode());
		assertEquals(403, this.cargoPublish(this.bob, "hidden-new").statusCode());
		this.expect(403, "DELETE", "/cargo/cargo-repo/api/v1/crates/hidden-crate/0.1.0/yank", this.bob, null);
	}

	@Test
	void ociPatternsRestrictCatalogTagsAndBlobs() throws Exception {
		JsonNode catalog = this.json("/oci/oci-repo/v2/_catalog", this.bob);
		assertEquals(List.of("team/app"), texts(catalog.get("repositories"), null));
		JsonNode root = this.json("/v2/_catalog", this.bob);
		assertTrue(texts(root.get("repositories"), null).contains("oci-repo/team/app"), root.toString());
		assertFalse(root.toString().contains("secret"), root.toString());
		this.expect(200, "GET", "/v2/oci-repo/team/app/tags/list", this.bob, null);
		this.expect(403, "GET", "/v2/oci-repo/secret/app/tags/list", this.bob, null);
		this.expect(403, "GET", "/v2/oci-repo/secret/app/manifests/1.0", this.bob, null);
		this.expect(200, "GET", "/v2/oci-repo/team/app/blobs/" + sha256("team-layer".getBytes(StandardCharsets.UTF_8)), this.bob, null);
		// Blobs are shared by the images of a repository, a blob of another image is not served through a readable image
		this.expect(404, "GET", "/v2/oci-repo/team/app/blobs/" + sha256("secret-layer".getBytes(StandardCharsets.UTF_8)), this.bob, null);
		this.expect(403, "POST", "/v2/oci-repo/secret/app/blobs/uploads/", this.bob, null);

		// Pushing an image bob may write, a mount from another image is answered with an upload instead
		byte[] layer = "bob-layer".getBytes(StandardCharsets.UTF_8);
		byte[] config = "{\"bob\":true}".getBytes(StandardCharsets.UTF_8);
		this.expect(202, "POST", "/v2/oci-repo/team/bob/blobs/uploads/?mount=" + sha256("secret-layer".getBytes(StandardCharsets.UTF_8)), this.bob, null);
		this.expect(201, this.sendBytes("POST", "/v2/oci-repo/team/bob/blobs/uploads/?digest=" + sha256(layer), this.bob, null, layer).statusCode());
		this.expect(201, this.sendBytes("POST", "/v2/oci-repo/team/bob/blobs/uploads/?digest=" + sha256(config), this.bob, null, config).statusCode());
		this.expect(201, this.sendBytes("PUT", "/v2/oci-repo/team/bob/manifests/1.0", this.bob, MANIFEST_TYPE, this.manifest(layer, config)).statusCode());
		this.expect(403, this.sendBytes("PUT", "/v2/oci-repo/secret/bob/manifests/1.0", this.bob, MANIFEST_TYPE, this.manifest(layer, config)).statusCode());

		// A manifest can not reference a layer of an image bob may not read, a digest from a build log would otherwise give him the layer.
		// The answer is the same as for a blob that does not exist, so the push tells nothing about the blobs of other images
		byte[] secret = "secret-layer".getBytes(StandardCharsets.UTF_8);
		HttpResponse<String> stolen = this.sendBytes("PUT", "/v2/oci-repo/team/thief/manifests/1.0", this.bob, MANIFEST_TYPE, this.manifest(secret, config));
		this.expect(400, stolen.statusCode());
		assertTrue(stolen.body().contains("MANIFEST_BLOB_UNKNOWN"), stolen.body());
		HttpResponse<String> unknown = this.sendBytes("PUT", "/v2/oci-repo/team/thief/manifests/1.0", this.bob, MANIFEST_TYPE, this.manifest("no such layer".getBytes(StandardCharsets.UTF_8), config));
		assertEquals(stolen.body().replace(sha256(secret), "<digest>"), unknown.body().replace(sha256("no such layer".getBytes(StandardCharsets.UTF_8)), "<digest>"));
		this.expect(404, "GET", "/v2/oci-repo/team/thief/blobs/" + sha256(secret), this.bob, null);
		// A layer of an image bob may read is referenced, and a layer bob uploads himself proves that he has its content
		this.expect(201, this.sendBytes("PUT", "/v2/oci-repo/team/reuse/manifests/1.0", this.bob, MANIFEST_TYPE, this.manifest("team-layer".getBytes(StandardCharsets.UTF_8), config)).statusCode());
		this.expect(201, this.sendBytes("POST", "/v2/oci-repo/team/owned/blobs/uploads/?digest=" + sha256(secret), this.bob, null, secret).statusCode());
		this.expect(201, this.sendBytes("PUT", "/v2/oci-repo/team/owned/manifests/1.0", this.bob, MANIFEST_TYPE, this.manifest(secret, config)).statusCode());
	}

	@Test
	void debianPatternsRestrictPoolDownloadsAndUploadsButNotTheIndexes() throws Exception {
		String allowed = "pool/stable/main/liba/libacme/libacme_1.0-1_amd64.deb";
		String hidden = "pool/stable/main/h/hidden/hidden_1.0-1_amd64.deb";
		List<String> files = texts(this.json("/api/repositories/debian/debian-repo/files", this.bob), "path");
		assertTrue(files.contains(allowed), files.toString());
		assertFalse(files.contains(hidden), files.toString());
		this.expect(200, "GET", "/debian/debian-repo/" + allowed, this.bob, null);
		this.expect(404, "GET", "/debian/debian-repo/" + hidden, this.bob, null);
		this.expect(200, "GET", "/debian/debian-repo/" + hidden, this.admin, null);
		// The signed indexes list every package, so they need read access to the whole repository
		this.expect(403, "GET", "/debian/debian-repo/dists/stable/InRelease", this.bob, null);
		this.expect(403, "GET", "/debian/debian-repo/dists/stable/main/binary-amd64/Packages", this.bob, null);
		this.expect(200, "GET", "/debian/debian-repo/dists/stable/InRelease", this.admin, null);
		this.expect(200, "GET", "/debian/debian-repo/public.key", this.bob, null);
		this.expect(201, this.sendBytes("PUT", "/debian/debian-repo/pool/stable/main/x.deb", this.bob, null, deb("libacme-dev")).statusCode());
		this.expect(403, this.sendBytes("PUT", "/debian/debian-repo/pool/stable/main/x.deb", this.bob, null, deb("hidden-dev")).statusCode());
		this.expect(403, "DELETE", "/debian/debian-repo/" + allowed, this.bob, null);
		this.grant("{\"repository\":\"debian-repo\",\"username\":\"bob\",\"pattern\":\"libacme-dev\",\"level\":\"DELETE\"}");
		this.expect(404, "DELETE", "/debian/debian-repo/" + hidden, this.bob, null);
		this.expect(403, "DELETE", "/debian/debian-repo/" + allowed, this.bob, null);
		this.expect(204, "DELETE", "/debian/debian-repo/pool/stable/main/liba/libacme-dev/libacme-dev_1.0-1_amd64.deb", this.bob, null);
	}
	
	@Test
	void existingPermissionsBecomeGrantsOfTheirUser() throws Exception {
		try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()); Statement statement = connection.createStatement()) {
			statement.execute("CREATE DATABASE migration_check");
		}
		String url = POSTGRES.getJdbcUrl().replaceFirst("/[^/?]+(\\?|$)", "/migration_check$1");
		DatabaseProvider provider = new DatabaseProvider(new DatabaseConfig(url, POSTGRES.getUsername(), POSTGRES.getPassword(), 2), SqlAuditUserProvider.empty());
		try {
			SqlDatabase database = provider.getDatabase();
			for (SqlTable<?> table : Tables.BASELINE) {
				database.table(table).createIfNotExists();
			}
			SqlMigrationRunner runner = SqlMigrationRunner.of(database);
			runner.register(Migrations.ALL);
			runner.migrateTo(Version.of(2, 2, 0));
			database.from(Tables.PERMISSIONS).insert(new PermissionEntity("*", "ci", "WRITE")).execute();
			database.from(Tables.PERMISSIONS).insert(new PermissionEntity("releases", "dev", "READ")).execute();
			runner.migrate();
			
			List<GrantEntity> grants = database.from(Tables.GRANTS).select().orderBy(Tables.GRANT_SUBJECT.ascending()).fetch();
			assertEquals(List.of(new GrantEntity("*", GrantEntity.USER, "ci", "", "WRITE"), new GrantEntity("releases", GrantEntity.USER, "dev", "", "READ")), grants);
			assertEquals(0, database.from(Tables.PERMISSIONS).select().count());
		} finally {
			provider.close();
		}
	}
	
	@Test
	void usersWithoutGrantsSeeNothing() throws Exception {
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"nobody\",\"password\":\"nobody-password-1\"}");
		String nobody = basic("nobody", "nobody-password-1");
		JsonNode repositories = this.json("/api/repositories", nobody);
		assertEquals(List.of("public-repo"), texts(repositories, "name"));
		assertEquals(0, this.json("/api/search?q=a", nobody).size());
		this.expect(403, "GET", "/api/repositories/npm/npm-repo/packages", nobody, null);
		this.expect(403, "GET", "/npm/npm-repo/@team%2fapp", nobody, null);
		this.expect(204, "DELETE", "/api/users/nobody", this.admin, null);
	}
}
