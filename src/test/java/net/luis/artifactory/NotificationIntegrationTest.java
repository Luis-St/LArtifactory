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
	private static final String SETTINGS = "/api/account/notifications";
	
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
	
	@Test
	void mailsFollowTheChoiceAndThePermissions() throws Exception {
		JsonNode reader = Json.parse(this.expect(200, "GET", SETTINGS, "reader", null).body());
		assertEquals(5, reader.get("availableEvents").size());
		assertEquals(0, reader.get("events").size(), "nothing is chosen by default");
		assertEquals("reader@example.com", reader.get("email").asString());
		assertEquals(0, Json.parse(this.expect(200, "GET", SETTINGS, "outsider", null).body()).get("availableEvents").size());
		assertEquals(8, Json.parse(this.expect(200, "GET", SETTINGS, "admin", null).body()).get("availableEvents").size());
		this.expect(400, "PUT", SETTINGS, "reader", "{\"events\":[\"repository.created\"]}");
		this.expect(400, "PUT", SETTINGS, "reader", "{\"events\":[\"artifact.published\"],\"repositories\":[\"secret\"]}");
		this.expect(400, "PUT", SETTINGS, "reader", "{\"events\":[\"artifact.published\"],\"repositories\":[]}");
		
		String content = "{\"events\":[\"artifact.published\",\"artifact.deleted\"]}";
		this.expect(200, "PUT", SETTINGS, "reader", content);
		this.expect(200, "PUT", SETTINGS, "partial", content);
		JsonNode admin = Json.parse(this.expect(200, "PUT", SETTINGS, "admin", "{\"events\":[\"artifact.deleted\",\"repository.created\",\"artifact.published\"],\"repositories\":[\"secret\"],\"ownChanges\":true}").body());
		assertEquals("secret", admin.get("repositories").get(0).asString());
		assertTrue(admin.get("ownChanges").asBoolean());
		
		this.expect(201, "PUT", "/generic/files/open/first.txt", "admin", "1");
		this.expect(201, "PUT", "/generic/files/closed/second.txt", "admin", "2");
		this.expect(201, "PUT", "/generic/secret/third.txt", "admin", "3");
		this.expect(201, "PUT", "/generic/files/open/own.txt", "reader", "4");
		this.expect(204, "DELETE", "/generic/files/open/own.txt", "reader", null);
		this.expect(201, "POST", "/api/repositories", "admin", "{\"name\":\"fresh\",\"type\":\"generic\"}");
		// Every user gets its mail in the same run, the admin sees the last event
		this.await(() -> this.mailsOf("admin").contains("Repository fresh created"));
		this.await(() -> this.mailsOf("reader").contains("closed/second.txt") && this.mailsOf("partial").contains("open/own.txt"));
		assertTrue(this.mailsOf("reader").contains("open/first.txt\n  by admin"), this.mailsOf("reader"));
		assertFalse(this.mailsOf("reader").contains("third.txt"), "no access to the repository");
		assertFalse(this.mailsOf("reader").contains("own.txt"), "own changes are left out");
		assertTrue(this.mailsOf("partial").contains("Artifact deleted from files"), this.mailsOf("partial"));
		assertFalse(this.mailsOf("partial").contains("second.txt"), "the pattern does not cover the path");
		assertTrue(this.mailsOf("admin").contains("third.txt"), "own changes are included");
		assertFalse(this.mailsOf("admin").contains("first.txt"), "the repository is not selected");
		
		// A revoked grant ends the mails and the choice, without a change of the settings
		this.expect(204, "DELETE", "/api/permissions?repository=files&username=reader", "admin", null);
		this.expect(201, "PUT", "/generic/files/open/after.txt", "admin", "5");
		this.await(() -> this.mailsOf("partial").contains("open/after.txt"));
		Thread.sleep(500);
		assertFalse(this.mailsOf("reader").contains("after.txt"), "the grant was revoked");
		assertEquals(0, Json.parse(this.expect(200, "GET", SETTINGS, "reader", null).body()).get("events").size());
		
		this.expect(204, "DELETE", "/api/users/partial", "admin", null);
		assertTrue(this.server.services().notifications().settings("partial").events().isEmpty(), "deleted with the user");
	}
}
