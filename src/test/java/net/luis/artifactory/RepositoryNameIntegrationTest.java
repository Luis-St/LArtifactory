package net.luis.artifactory;

import net.luis.artifactory.config.*;
import net.luis.artifactory.database.DatabaseProvider;
import net.luis.artifactory.database.Migrations;
import net.luis.artifactory.mail.Mail;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.util.Json;
import net.luis.utils.io.database.audit.SqlAuditUserProvider;
import net.luis.utils.io.database.migration.SqlMigrationRunner;
import net.luis.utils.util.Version;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;

import static net.luis.artifactory.database.Tables.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that repositories of different types can share a name and that a database that identified them by their name is migrated to ids,
 * against a server with a PostgreSQL container, skipped if docker is not available.<br>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RepositoryNameIntegrationTest {
	
	private static final String PASSWORD = "some-password-123";
	private static final String JAR = "/net/example/lib/1.0/lib-1.0.jar";
	
	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
	
	@TempDir
	static Path storage;
	
	private final HttpClient client = HttpClient.newHttpClient();
	private Application.Server server;
	private String base;
	
	@BeforeAll
	void start() throws Exception {
		int port;
		try (ServerSocket socket = new ServerSocket(0)) {
			port = socket.getLocalPort();
		}
		ServerConfig config = ServerConfig.from(Env.of(Map.of(EnvKeys.PORT, String.valueOf(port), EnvKeys.STORAGE_PATH, storage.toString(), EnvKeys.ADMIN_PASSWORD, PASSWORD,
			EnvKeys.HOST_REPOSITORIES, "mapped.example.com=mapped")));
		this.server = Application.start(config, new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), new MailSender() {
			@Override
			public boolean available() {
				return false;
			}
			
			@Override
			public void send(String to, Mail mail) {}
		});
		this.base = "http://localhost:" + this.server.port();
		this.expect(201, "POST", "/api/users", "admin", "{\"username\":\"alice\",\"password\":\"" + PASSWORD + "\"}");
	}
	
	@AfterAll
	void stop() {
		if (this.server != null) {
			this.server.stop();
		}
	}
	
	private HttpResponse<String> expect(int status, String method, String path, String user, String body) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path))
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
			.header("Authorization", "Basic " + Base64.getEncoder().encodeToString((user + ":" + PASSWORD).getBytes(StandardCharsets.UTF_8)));
		if (path.startsWith("/api")) {
			builder.header("Content-Type", "application/json");
		}
		HttpResponse<String> response = this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
		assertEquals(status, response.statusCode(), method + " " + path + ": " + response.body());
		return response;
	}
	
	private JsonNode json(String path) throws Exception {
		return Json.parse(this.expect(200, "GET", path, "admin", null).body());
	}
	
	private JsonNode create(String type, String name, String rest) throws Exception {
		return Json.parse(this.expect(201, "POST", "/api/repositories", "admin", "{\"name\":\"" + name + "\",\"type\":\"" + type + "\"" + rest + "}").body());
	}
	
	@Test
	void repositoriesOfDifferentTypesShareAName() throws Exception {
		String maven = this.create("maven", "libraries", "").get("id").asString();
		String cargo = this.create("cargo", "libraries", "").get("id").asString();
		this.create("generic", "libraries", "");
		assertNotEquals(maven, cargo);
		this.expect(409, "POST", "/api/repositories", "admin", "{\"name\":\"libraries\",\"type\":\"cargo\"}");
		
		// The same path in two of them holds different content
		this.expect(201, "PUT", "/maven/libraries" + JAR, "admin", "maven");
		this.expect(201, "PUT", "/generic/libraries" + JAR, "admin", "generic");
		assertEquals("maven", this.expect(200, "GET", "/maven/libraries" + JAR, "admin", null).body());
		assertEquals("generic", this.expect(200, "GET", "/generic/libraries" + JAR, "admin", null).body());
		assertEquals(0, this.json("/api/repositories/cargo/libraries/files").size());
		assertEquals(1, this.json("/api/repositories/maven/libraries/files").size());
		assertEquals("maven/libraries", this.json("/api/repositories/maven/libraries/files").get(0).get("repository").asString());
		assertEquals(2, this.json("/api/files?repository=libraries&sort=repository").size());
		assertEquals(1, this.json("/api/files?repository=maven/libraries").size());
		
		// A grant, a setting and a virtual repository belong to one of them, a name several have is not guessed
		this.expect(400, "PUT", "/api/permissions", "admin", "{\"repository\":\"libraries\",\"username\":\"alice\",\"level\":\"READ\"}");
		this.expect(200, "PUT", "/api/permissions", "admin", "{\"repository\":\"maven/libraries\",\"username\":\"alice\",\"level\":\"READ\"}");
		this.expect(200, "GET", "/maven/libraries" + JAR, "alice", null);
		this.expect(403, "GET", "/generic/libraries" + JAR, "alice", null);
		this.expect(200, "PATCH", "/api/repositories/generic/libraries/settings", "admin", "{\"storage.max-size\":8}");
		this.expect(507, "PUT", "/generic/libraries/large.txt", "admin", "more than the quota");
		this.expect(201, "PUT", "/maven/libraries/net/example/lib/1.0/lib-1.0.pom", "admin", "more than the quota");
		assertEquals("[\"libraries\"]", this.create("maven", "libraries-all", ",\"members\":[\"libraries\"]").get("members").toString());
		assertEquals("maven", this.expect(200, "GET", "/maven/libraries-all" + JAR, "admin", null).body());
		assertEquals(0, this.json("/api/audit?action=artifact.publish&repository=cargo/libraries").size());
		assertEquals(2, this.json("/api/audit?action=artifact.publish&repository=maven/libraries").size());
		
		// Deleting one leaves the others with their content
		this.expect(204, "DELETE", "/api/repositories/generic/libraries", "admin", null);
		this.expect(404, "GET", "/generic/libraries" + JAR, "admin", null);
		assertEquals("maven", this.expect(200, "GET", "/maven/libraries" + JAR, "alice", null).body());
		// A new repository with the name of a deleted one starts empty
		this.create("generic", "libraries", "");
		this.expect(404, "GET", "/generic/libraries" + JAR, "admin", null);
	}
	
	@Test
	void hostMappingsKeepTheirRepository() throws Exception {
		this.create("npm", "mapped", "");
		assertEquals("http://mapped.example.com", this.json("/api/repositories/npm/mapped").get("url").asString());
		this.create("generic", "mapped", "");
		assertEquals("http://mapped.example.com", this.json("/api/repositories/npm/mapped").get("url").asString(), "the mapping names no type, it stays with the older one");
		assertEquals(this.base + "/generic/mapped", this.json("/api/repositories/generic/mapped").get("url").asString());
	}
	
	@Test
	void importsOnlyConflictWithTheSameType() throws Exception {
		this.create("generic", "moved", "");
		this.expect(201, "PUT", "/generic/moved/a.txt", "admin", "archived");
		String id = Json.parse(this.expect(202, "POST", "/api/backups", "admin", "{\"kind\":\"repositories\",\"repositories\":[\"moved\"]}").body()).get("id").asString();
		for (int i = 0; i < 100 && !"completed".equals(this.json("/api/backups/" + id).get("status").asString()); i++) {
			Thread.sleep(50);
		}
		this.expect(204, "DELETE", "/api/repositories/generic/moved", "admin", null);
		this.create("maven", "moved", "");
		this.expect(202, "POST", "/api/backups/" + id + "/import", "admin", "{\"conflict\":\"skip\"}");
		JsonNode report = null;
		for (int i = 0; i < 100 && (report == null || report.isNull() || !"completed".equals(report.get("status").asString())); i++) {
			Thread.sleep(50);
			report = this.json("/api/backups/" + id).get("lastImport");
		}
		assertEquals("created", Objects.requireNonNull(report).get("repositories").get(0).get("action").asString(), report.toString());
		assertEquals("archived", this.expect(200, "GET", "/generic/moved/a.txt", "admin", null).body());
	}
	
	@Test
	void namesBecomeIds() throws Exception {
		try (Connection connection = this.connect("postgres"); Statement statement = connection.createStatement()) {
			statement.execute("CREATE DATABASE legacy");
		}
		DatabaseProvider provider = new DatabaseProvider(new DatabaseConfig(this.url("legacy"), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), SqlAuditUserProvider.empty());
		try {
			this.createLegacySchema(provider);
			provider.initialize();
			try (Connection connection = this.connect("legacy"); Statement statement = connection.createStatement()) {
				String libraries = single(statement, "SELECT id FROM repositories WHERE name = 'libraries'");
				String tools = single(statement, "SELECT id FROM repositories WHERE name = 'tools'");
				assertEquals(36, libraries.length());
				assertNotEquals(libraries, tools);
				assertEquals(libraries, single(statement, "SELECT repository FROM files"));
				assertEquals(libraries, single(statement, "SELECT member FROM virtual_members"));
				assertEquals(tools, single(statement, "SELECT repository FROM virtual_members"));
				assertEquals(libraries, single(statement, "SELECT repository FROM access_grants WHERE subject = 'alice'"));
				assertEquals("*", single(statement, "SELECT repository FROM access_grants WHERE subject = 'bob'"));
				assertEquals("maven/libraries", single(statement, "SELECT repository FROM audit_log WHERE id = 'a1'"));
				assertEquals("gone", single(statement, "SELECT repository FROM audit_log WHERE id = 'a2'"), "a deleted repository only has its name");
				assertEquals(libraries + "," + tools, single(statement, "SELECT repositories FROM mail_notifications"));
				statement.executeUpdate("INSERT INTO repositories (id, name, type, public_read, allow_redeploy, created_at) VALUES ('x', 'libraries', 'cargo', false, false, now())");
				assertThrows(SQLException.class, () -> statement.executeUpdate(
					"INSERT INTO repositories (id, name, type, public_read, allow_redeploy, created_at) VALUES ('y', 'libraries', 'cargo', false, false, now())"));
			}
			provider.initialize();
		} finally {
			provider.close();
		}
	}
	
	/**
	 * The schema before the repositories had ids, with a few rows.<br>
	 */
	private void createLegacySchema(DatabaseProvider provider) throws Exception {
		try (Connection connection = this.connect("legacy"); Statement statement = connection.createStatement()) {
			statement.execute("CREATE TABLE repositories (name varchar(64) PRIMARY KEY, type varchar(16) NOT NULL, description text, public_read boolean NOT NULL, allow_redeploy boolean NOT NULL, "
				+ "created_at timestamp(6) with time zone NOT NULL, mutable_tags text)");
		}
		for (var table : BASELINE) {
			provider.getDatabase().table(table).createIfNotExists();
		}
		SqlMigrationRunner runner = SqlMigrationRunner.of(provider.getDatabase());
		runner.register(Migrations.ALL.stream().filter(migration -> migration.version().compareTo(Version.of(3, 0, 0)) < 0).toList());
		runner.migrate();
		try (Connection connection = this.connect("legacy"); Statement statement = connection.createStatement()) {
			statement.executeUpdate("INSERT INTO repositories (name, type, public_read, allow_redeploy, created_at) VALUES ('libraries', 'maven', false, false, now()), ('tools', 'maven', false, false, now())");
			statement.executeUpdate("INSERT INTO virtual_members (repository, member, position) VALUES ('tools', 'libraries', 0)");
			statement.executeUpdate("INSERT INTO files (repository, path, size, sha256, sha1, md5, sha512, content_type, created_at) VALUES ('libraries', 'a', 1, 'a', 'a', 'a', 'a', 'a', now())");
			statement.executeUpdate("INSERT INTO access_grants (repository, subject_type, subject, pattern, level) VALUES ('libraries', 'user', 'alice', '', 'READ'), ('*', 'user', 'bob', '', 'READ')");
			statement.executeUpdate("INSERT INTO audit_log (id, timestamp, action, repository) VALUES ('a1', now(), 'x', 'libraries'), ('a2', now(), 'x', 'gone')");
			statement.executeUpdate("INSERT INTO mail_notifications (id, username, name, active, events, repositories, own_changes, created_at) VALUES ('n', 'alice', 'x', true, '[]', 'libraries,tools', false, now())");
		}
	}
	
	private String url(String database) {
		return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getMappedPort(5432) + "/" + database;
	}
	
	private Connection connect(String database) throws SQLException {
		return DriverManager.getConnection(this.url(database), POSTGRES.getUsername(), POSTGRES.getPassword());
	}
	
	private static String single(Statement statement, String sql) throws SQLException {
		try (ResultSet result = statement.executeQuery(sql)) {
			assertTrue(result.next(), sql);
			String value = result.getString(1);
			assertFalse(result.next(), sql);
			return value;
		}
	}
}
