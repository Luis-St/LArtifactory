package net.luis.artifactory;

import net.luis.artifactory.config.*;
import net.luis.artifactory.mail.Mail;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.util.Json;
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
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the mail notifications against a server with a PostgreSQL container, skipped if docker is not available.<br>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NotificationIntegrationTest {
	
	private static final String PASSWORD = "some-password-123";
	private static final String SETTINGS = "/api/notifications";
	
	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
	
	@TempDir
	static Path storage;
	
	private final HttpClient client = HttpClient.newHttpClient();
	/** The text of all mails by address. */
	private final Map<String, String> mails = new ConcurrentHashMap<>();
	private Application.Server server;
	private String base;
	
	@BeforeAll
	void start() throws Exception {
		int port;
		try (ServerSocket socket = new ServerSocket(0)) {
			port = socket.getLocalPort();
		}
		ServerConfig config = ServerConfig.from(Env.of(Map.of(EnvKeys.PORT, String.valueOf(port), EnvKeys.STORAGE_PATH, storage.toString(), EnvKeys.ADMIN_PASSWORD, PASSWORD)));
		this.server = Application.start(config, new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), new MailSender() {
			@Override
			public boolean available() {
				return true;
			}
			
			@Override
			public void send(String to, Mail mail) {
				NotificationIntegrationTest.this.mails.merge(to, mail.text(), String::concat);
			}
		});
		this.base = "http://localhost:" + this.server.port();
		this.expect(200, "PATCH", "/api/settings", "admin", "{\"notifications.mail.delay\":0}");
		for (String repository : List.of("files", "secret")) {
			this.expect(201, "POST", "/api/repositories", "admin", "{\"name\":\"" + repository + "\",\"type\":\"generic\"}");
		}
		for (String user : List.of("reader", "partial", "outsider")) {
			this.expect(201, "POST", "/api/users", "admin", "{\"username\":\"" + user + "\",\"password\":\"" + PASSWORD + "\"}");
		}
		for (String user : List.of("admin", "reader", "partial")) {
			this.server.services().users().setEmail(user, user + "@example.com");
		}
		this.expect(200, "PUT", "/api/permissions", "admin", "{\"repository\":\"files\",\"username\":\"reader\",\"level\":\"DELETE\"}");
		this.expect(200, "PUT", "/api/permissions", "admin", "{\"repository\":\"files\",\"username\":\"partial\",\"pattern\":\"open/**\",\"level\":\"READ\"}");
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
	
	private void await(BooleanSupplier condition) throws InterruptedException {
		for (int i = 0; i < 200 && !condition.getAsBoolean(); i++) {
			Thread.sleep(100);
		}
		assertTrue(condition.getAsBoolean(), this.mails.toString());
	}
	
	private String mailsOf(String user) {
		return this.mails.getOrDefault(user + "@example.com", "");
	}
	
	private JsonNode json(int status, String method, String path, String user, String body) throws Exception {
		return Json.parse(this.expect(status, method, path, user, body).body());
	}
	
	private static String body(String name, String rest) {
		return "{\"name\":\"" + name + "\"," + rest + "}";
	}
	
	@Test
	void managesOnlyOwnNotifications() throws Exception {
		assertEquals(6, this.json(200, "GET", SETTINGS + "/options", "reader", null).get("events").size());
		assertEquals("reader@example.com", this.json(200, "GET", SETTINGS + "/options", "reader", null).get("email").asString());
		assertEquals(0, this.json(200, "GET", SETTINGS + "/options", "outsider", null).get("events").size());
		assertEquals(9, this.json(200, "GET", SETTINGS + "/options", "admin", null).get("events").size());
		
		for (String rest : List.of("\"events\":[]", "\"events\":[{\"event\":\"repository.created\"}]", "\"events\":[{\"event\":\"artifact.published\"},{\"event\":\"artifact.published\"}]",
			"\"events\":[{\"event\":\"artifact.published\",\"minSeverity\":\"high\"}]", "\"events\":[{\"event\":\"artifact.published\"}],\"repositories\":[\"secret\"]",
			"\"events\":[{\"event\":\"artifact.published\"}],\"repositories\":[]")) {
			this.expect(400, "POST", SETTINGS, "reader", body("x", rest));
		}
		this.expect(400, "POST", SETTINGS, "reader", body("x", "\"events\":[{\"event\":\"artifact.published\"}],\"repositoryTypes\":[\"floppy\"]"));
		this.expect(400, "POST", SETTINGS, "reader", body("x", "\"events\":[{\"event\":\"artifact.published\"}],\"repositoryTypes\":[]"));
		this.expect(400, "POST", SETTINGS, "reader", body(" ", "\"events\":[{\"event\":\"artifact.published\"}]"));
		
		JsonNode created = this.json(201, "POST", SETTINGS, "reader", body("Worst", "\"description\":\" For the team \",\"events\":[{\"event\":\"vulnerability.found\",\"minSeverity\":\"critical\"}],\"repositories\":[\"files\"]"));
		String path = SETTINGS + "/" + created.get("id").asString();
		assertEquals("critical", created.get("events").get(0).get("minSeverity").asString());
		assertEquals("For the team", created.get("description").asString());
		assertEquals(0, created.get("repositoryTypes").size());
		assertTrue(created.get("active").asBoolean());
		for (String method : List.of("GET", "DELETE")) {
			this.expect(404, method, path, "admin", null);
		}
		this.expect(404, "PATCH", path, "partial", "{\"active\":false}");
		assertFalse(this.json(200, "PATCH", path, "reader", "{\"active\":false}").get("active").asBoolean());
		JsonNode replaced = this.json(200, "PUT", path, "reader", body("Renamed", "\"active\":false,\"events\":[{\"event\":\"package.promoted\",\"mode\":\"copy\"}]"));
		assertEquals("Renamed", replaced.get("name").asString());
		assertTrue(replaced.get("repositories").isNull());
		assertEquals(created.get("createdAt").asString(), replaced.get("createdAt").asString());
		
		replaced = this.json(200, "PUT", path, "reader", body("Renamed", "\"events\":[{\"event\":\"package.promoted\"}],\"repositoryTypes\":[\"generic\"]"));
		assertEquals("generic", replaced.get("repositoryTypes").get(0).asString());
		assertEquals(0, replaced.get("repositories").size());
		assertTrue(replaced.get("description").isNull());
		
		this.expect(204, "POST", path + "/test", "reader", null);
		assertTrue(this.mailsOf("reader").contains("This is a test"), this.mailsOf("reader"));
		assertTrue(this.mailsOf("reader").contains("promoted to generic/files"), "a repository of the type");
		this.expect(429, "POST", path + "/test", "reader", null);
		this.expect(204, "DELETE", path, "reader", null);
		this.expect(404, "GET", path, "reader", null);
	}
	
	@Test
	void mailsFollowTheNotificationsAndThePermissions() throws Exception {
		String content = "\"events\":[{\"event\":\"artifact.published\"},{\"event\":\"artifact.deleted\"}]";
		this.expect(201, "POST", SETTINGS, "reader", body("Content", content));
		this.expect(201, "POST", SETTINGS, "reader", body("Overlapping", "\"events\":[{\"event\":\"artifact.published\",\"pattern\":\"open/*\"}]"));
		String partial = this.json(201, "POST", SETTINGS, "partial", body("Content", content)).get("id").asString();
		this.expect(201, "POST", SETTINGS, "admin", body("Secret", content + ",\"repositories\":[\"secret\"],\"ownChanges\":true"));
		this.expect(201, "POST", SETTINGS, "admin", body("Repositories", "\"events\":[{\"event\":\"repository.created\",\"types\":[\"generic\"]}],\"ownChanges\":true"));
		this.expect(201, "POST", SETTINGS, "admin", body("Disabled", content + ",\"active\":false,\"ownChanges\":true"));
		
		this.expect(201, "PUT", "/generic/files/open/first.txt", "admin", "1");
		this.expect(201, "PUT", "/generic/files/closed/second.txt", "admin", "2");
		this.expect(201, "PUT", "/generic/secret/third.txt", "admin", "3");
		this.expect(201, "PUT", "/generic/files/open/own.txt", "reader", "4");
		this.expect(204, "DELETE", "/generic/files/open/own.txt", "reader", null);
		this.expect(201, "POST", "/api/repositories", "admin", "{\"name\":\"fresh-npm\",\"type\":\"npm\"}");
		this.expect(201, "POST", "/api/repositories", "admin", "{\"name\":\"fresh\",\"type\":\"generic\"}");
		// The admin gets the last event, the mails of the others belong to the same or an earlier run
		this.await(() -> this.mailsOf("admin").contains("Repository generic/fresh created"));
		this.await(() -> this.mailsOf("reader").contains("closed/second.txt") && this.mailsOf("partial").contains("open/own.txt"));
		String reader = this.mailsOf("reader");
		assertTrue(reader.contains("open/first.txt\n  by admin"), reader);
		assertEquals(reader.indexOf("open/first.txt"), reader.lastIndexOf("open/first.txt"), "an event two notifications react to is listed once");
		assertFalse(reader.contains("third.txt"), "no access to the repository");
		assertFalse(reader.contains("own.txt"), "own changes are left out");
		assertTrue(this.mailsOf("partial").contains("Artifact deleted from generic/files"), this.mailsOf("partial"));
		assertFalse(this.mailsOf("partial").contains("second.txt"), "the grant does not cover the path");
		assertTrue(this.mailsOf("admin").contains("third.txt"), "own changes are included");
		assertFalse(this.mailsOf("admin").contains("first.txt"), "the notification without a limit is disabled");
		assertFalse(this.mailsOf("admin").contains("fresh-npm"), "another type");
		
		// A revoked grant ends the mails, the notification stays
		this.expect(204, "DELETE", "/api/permissions?repository=files&username=reader", "admin", null);
		try {
			this.expect(201, "PUT", "/generic/files/open/after.txt", "admin", "5");
			this.await(() -> this.mailsOf("partial").contains("open/after.txt"));
			Thread.sleep(500);
			assertFalse(this.mailsOf("reader").contains("after.txt"), "the grant was revoked");
			assertEquals(0, this.json(200, "GET", SETTINGS, "reader", null).get(0).get("events").size());
		} finally {
			this.expect(200, "PUT", "/api/permissions", "admin", "{\"repository\":\"files\",\"username\":\"reader\",\"level\":\"DELETE\"}");
		}
		
		// A type includes a repository that is created after the notification
		this.expect(201, "POST", SETTINGS, "admin", body("Generic", "\"events\":[{\"event\":\"artifact.published\"}],\"repositoryTypes\":[\"generic\"],\"ownChanges\":true"));
		this.expect(201, "POST", "/api/repositories", "admin", "{\"name\":\"later\",\"type\":\"generic\"}");
		this.expect(201, "PUT", "/generic/later/new.txt", "admin", "6");
		this.await(() -> this.mailsOf("admin").contains("published in generic/later"));
		
		this.expect(204, "DELETE", "/api/users/partial", "admin", null);
		assertNull(this.server.services().notifications().get("partial", partial), "deleted with the user");
	}
}
