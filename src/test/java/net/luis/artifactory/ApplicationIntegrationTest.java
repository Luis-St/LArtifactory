package net.luis.artifactory;

import net.luis.artifactory.auth.Totp;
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
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Starts the server against a PostgreSQL container and checks it over http, skipped if docker is not available.<br>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApplicationIntegrationTest {
	
	private static final String ADMIN_PASSWORD = "admin-password-123";
	
	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");
	
	@TempDir
	static Path storage;
	
	private final HttpClient client = HttpClient.newHttpClient();
	private final BlockingQueue<Mail> mails = new LinkedBlockingQueue<>();
	private Application.Server server;
	private String base;
	
	private static String npmPublishBody(String name, String version) {
		return npmPublishBody(name, version, 16);
	}
	
	private static String npmPublishBody(String name, String version, int tarballSize) {
		String data = Base64.getEncoder().encodeToString(new byte[tarballSize]);
		return "{\"name\":\"" + name + "\",\"versions\":{\"" + version + "\":{\"name\":\"" + name + "\",\"version\":\"" + version + "\"}}," +
			"\"dist-tags\":{\"latest\":\"" + version + "\"},\"_attachments\":{\"" + name + "-" + version + ".tgz\":{\"data\":\"" + data + "\",\"length\":" + tarballSize + "}}}";
	}
	
	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}
	
	private static String sha256(byte[] data) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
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
			EnvKeys.LOGIN_MAX_FAILURES, "3",
			EnvKeys.MAX_BUFFERED_UPLOAD_SIZE, "4"
		)));
		this.server = Application.start(config, new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), new MailSender() {
			@Override
			public boolean available() {
				return true;
			}
			
			@Override
			public void send(String to, net.luis.artifactory.mail.Mail mail) {
				ApplicationIntegrationTest.this.mails.add(new Mail(to, mail.subject(), mail.text()));
			}
		});
		this.base = "http://localhost:" + this.server.port();
		
		this.send("POST", "/api/users", basic("admin", ADMIN_PASSWORD), "{\"username\":\"second-admin\",\"password\":\"second-password-1\",\"admin\":true}");
		this.send("POST", "/api/users", basic("admin", ADMIN_PASSWORD), "{\"username\":\"dev\",\"password\":\"developer-pass-1\"}");
		for (String repository : List.of("{\"name\":\"files\",\"type\":\"generic\"}", "{\"name\":\"maven\",\"type\":\"maven\"}", "{\"name\":\"npm\",\"type\":\"npm\"}", "{\"name\":\"cargo\",\"type\":\"cargo\"}", "{\"name\":\"oci\",\"type\":\"oci\"}")) {
			assertEquals(201, this.send("POST", "/api/repositories", basic("admin", ADMIN_PASSWORD), repository).statusCode());
		}
	}
	
	@AfterAll
	void stop() {
		if (this.server != null) {
			this.server.stop();
		}
	}
	
	private String mailMatching(String to, String regex) throws InterruptedException {
		Mail mail = this.mails.poll(10, TimeUnit.SECONDS);
		assertNotNull(mail, "no mail was sent");
		assertEquals(to, mail.to());
		Matcher matcher = Pattern.compile(regex).matcher(mail.text());
		assertTrue(matcher.find(), mail.text());
		return matcher.group(1);
	}
	
	private String password(String password) {
		return "{\"password\":\"" + password + "\"}";
	}
	
	@Test
	void twoFactorAuthenticationAndPasswordRecovery() throws Exception {
		String password = "mfa-password-12";
		assertEquals(201, this.send("POST", "/api/users", basic("admin", ADMIN_PASSWORD), "{\"username\":\"mfa\",\"password\":\"" + password + "\"}").statusCode());
		HttpResponse<String> created = this.send("POST", "/api/session", basic("mfa", password), "{}");
		assertEquals(201, created.statusCode(), created.body());
		String session = "Bearer " + Json.parse(created.body()).get("token").asString();
		String accessToken = this.createToken(session);
		
		// Email address, verified with a code
		assertEquals(403, this.send("POST", "/api/account/email", session, "{\"email\":\"mfa@example.com\",\"password\":\"wrong-password\"}").statusCode());
		assertEquals(202, this.send("POST", "/api/account/email", session, "{\"email\":\"MFA@example.com\",\"password\":\"" + password + "\"}").statusCode());
		String verification = this.mailMatching("mfa@example.com", "code is:\\s+(\\d{6})");
		assertEquals(400, this.send("POST", "/api/account/email/verify", session, "{\"code\":\"000000x\"}").statusCode());
		HttpResponse<String> verified = this.send("POST", "/api/account/email/verify", session, "{\"code\":\"" + verification + "\"}");
		assertEquals(200, verified.statusCode(), verified.body());
		assertEquals("mfa@example.com", Json.parse(verified.body()).get("email").asString());
		
		// Authenticator app, the first factor returns the recovery codes
		HttpResponse<String> setup = this.send("POST", "/api/account/mfa/totp/setup", session, this.password(password));
		assertEquals(200, setup.statusCode(), setup.body());
		String secret = Json.parse(setup.body()).get("secret").asString();
		assertTrue(Json.parse(setup.body()).get("uri").asString().startsWith("otpauth://totp/"));
		HttpResponse<String> enabled = this.send("POST", "/api/account/mfa/totp/enable", session, "{\"code\":\"" + Totp.code(secret, Totp.step(java.time.Instant.now())) + "\"}");
		assertEquals(200, enabled.statusCode(), enabled.body());
		List<String> codes = new ArrayList<>();
		Json.parse(enabled.body()).get("recoveryCodes").forEach(code -> codes.add(code.asString()));
		assertEquals(8, codes.size());
		codes.forEach(code -> assertTrue(code.matches("[A-Z]{4}-[A-Z]{4}"), code));
		// With two-factor authentication a change of the account security needs a second factor besides the password
		assertEquals(403, this.send("POST", "/api/account/mfa/email/enable", session, this.password(password)).statusCode());
		String nextCode = Totp.code(secret, Totp.step(java.time.Instant.now()) + 1);
		HttpResponse<String> emailEnabled = this.send("POST", "/api/account/mfa/email/enable", session, "{\"password\":\"" + password + "\",\"code\":\"" + nextCode + "\"}");
		assertEquals(200, emailEnabled.statusCode(), emailEnabled.body());
		assertTrue(Json.parse(emailEnabled.body()).get("recoveryCodes").isNull(), "the existing recovery codes stay valid");
		
		// A confirmation code by email is accepted as the second factor of a change
		assertEquals(204, this.send("POST", "/api/account/mfa/email/code", session, null).statusCode());
		String confirmation = this.mailMatching("mfa@example.com", "is:\\s+(\\d{6})");
		String wrong = "000000".equals(confirmation) ? "111111" : "000000";
		assertEquals(403, this.send("POST", "/api/account/mfa/recovery-codes", session, "{\"password\":\"" + password + "\",\"code\":\"" + wrong + "\"}").statusCode());
		HttpResponse<String> regenerated = this.send("POST", "/api/account/mfa/recovery-codes", session, "{\"password\":\"" + password + "\",\"code\":\"" + confirmation + "\"}");
		assertEquals(200, regenerated.statusCode(), regenerated.body());
		codes.clear();
		Json.parse(regenerated.body()).get("recoveryCodes").forEach(code -> codes.add(code.asString()));
		assertEquals(8, codes.size());
		assertEquals(403, this.send("POST", "/api/account/mfa/recovery-codes", session, "{\"password\":\"" + password + "\",\"code\":\"" + confirmation + "\"}").statusCode(), "a confirmation code is used once");
		
		// The password alone no longer authenticates
		assertEquals(401, this.send("GET", "/api/me", basic("mfa", password), null).statusCode());
		HttpResponse<String> challenge = this.send("POST", "/api/session", basic("mfa", password), "{}");
		assertEquals(200, challenge.statusCode(), challenge.body());
		JsonNode challengeJson = Json.parse(challenge.body());
		assertTrue(challengeJson.get("mfaRequired").asBoolean());
		assertEquals("m***@example.com", challengeJson.get("emailHint").asString());
		String id = challengeJson.get("challenge").asString();
		assertEquals(401, this.send("POST", "/api/session/mfa", null, "{\"challenge\":\"" + id + "\",\"method\":\"totp\",\"code\":\"000000\"}").statusCode());
		// A wrong second factor after the correct password is mailed to the user
		assertEquals("authenticator app", this.mailMatching("mfa@example.com", "entered a code of your (authenticator app) that is not valid"));
		HttpResponse<String> completed = this.send("POST", "/api/session/mfa", null, "{\"challenge\":\"" + id + "\",\"method\":\"recovery\",\"code\":\"" + codes.getFirst().toLowerCase(Locale.ROOT) + "\"}");
		assertEquals(201, completed.statusCode(), completed.body());
		assertEquals(200, this.send("GET", "/api/me", "Bearer " + Json.parse(completed.body()).get("token").asString(), null).statusCode());
		assertEquals(401, this.send("POST", "/api/session/mfa", null, "{\"challenge\":\"" + id + "\",\"method\":\"recovery\",\"code\":\"" + codes.get(1) + "\"}").statusCode(), "a challenge creates one session");
		
		// A used recovery code is spent, a code by email completes a new challenge
		id = Json.parse(this.send("POST", "/api/session", basic("mfa", password), "{}").body()).get("challenge").asString();
		assertEquals(401, this.send("POST", "/api/session/mfa", null, "{\"challenge\":\"" + id + "\",\"method\":\"recovery\",\"code\":\"" + codes.getFirst() + "\"}").statusCode());
		assertEquals("recovery code", this.mailMatching("mfa@example.com", "entered a (recovery code) that is not valid"));
		// Only the first wrong code of a sign in sends a mail, the code by email below is the next mail
		assertEquals(401, this.send("POST", "/api/session/mfa", null, "{\"challenge\":\"" + id + "\",\"method\":\"totp\",\"code\":\"000000\"}").statusCode());
		assertEquals(204, this.send("POST", "/api/session/mfa/email", null, "{\"challenge\":\"" + id + "\"}").statusCode());
		String emailCode = this.mailMatching("mfa@example.com", "code is:\\s+(\\d{6})");
		assertEquals(201, this.send("POST", "/api/session/mfa", null, "{\"challenge\":\"" + id + "\",\"method\":\"email\",\"code\":\"" + emailCode + "\"}").statusCode());
		
		// Password recovery by email, the authenticator app (or a recovery code) is still required
		assertEquals(202, this.send("POST", "/api/password-reset", null, "{\"login\":\"nobody@example.com\"}").statusCode());
		assertEquals(202, this.send("POST", "/api/password-reset", null, "{\"login\":\"mfa@example.com\"}").statusCode());
		String token = this.mailMatching("mfa@example.com", "reset code:\\s+(\\S+)");
		HttpResponse<String> check = this.send("POST", "/api/password-reset/check", null, "{\"token\":\"" + token + "\"}");
		assertEquals(200, check.statusCode(), check.body());
		assertTrue(Json.parse(check.body()).get("totpRequired").asBoolean());
		String newPassword = "mfa-password-new";
		assertEquals(400, this.send("POST", "/api/password-reset/complete", null, "{\"token\":\"" + token + "\",\"password\":\"" + newPassword + "\"}").statusCode());
		assertEquals(204, this.send("POST", "/api/password-reset/complete", null, "{\"token\":\"" + token + "\",\"password\":\"" + newPassword + "\",\"code\":\"" + codes.get(2) + "\",\"revokeTokens\":true}").statusCode());
		assertEquals(401, this.send("GET", "/api/me", session, null).statusCode(), "the reset ends all sessions");
		assertEquals(401, this.send("GET", "/api/me", basic("__token__", accessToken), null).statusCode(), "the reset revoked the access tokens");
		assertEquals(400, this.send("POST", "/api/password-reset/check", null, "{\"token\":\"" + token + "\"}").statusCode(), "a reset token is used once");
		assertEquals(200, this.send("POST", "/api/session", basic("mfa", newPassword), "{}").statusCode());
		
		// An administrator turns two-factor authentication off for a user that lost every factor
		assertEquals(204, this.send("DELETE", "/api/users/mfa/mfa", basic("admin", ADMIN_PASSWORD), null).statusCode());
		assertEquals(200, this.send("GET", "/api/me", basic("mfa", newPassword), null).statusCode());
		assertTrue(this.mails.isEmpty(), this.mails.toString());
	}
	
	@Test
	void healthIsUp() throws Exception {
		HttpResponse<String> response = this.send("GET", "/health", null, null);
		assertEquals(200, response.statusCode());
		assertEquals("UP", Json.parse(response.body()).get("database").asString());
	}
	
	@Test
	void migrationsCreateIndexesAndSessions() throws Exception {
		try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
			 ResultSet result = connection.createStatement().executeQuery("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'")) {
			Set<String> indexes = new HashSet<>();
			while (result.next()) {
				indexes.add(result.getString(1));
			}
			assertTrue(indexes.containsAll(Set.of("idx_files_sha256", "idx_files_package_version", "idx_tokens_username", "idx_sessions_username")), indexes.toString());
		}
	}
	
	@Test
	void sessionReplacesStoredPassword() throws Exception {
		HttpResponse<String> created = this.send("POST", "/api/session", basic("second-admin", "second-password-1"), "{\"remember\":true}");
		assertEquals(201, created.statusCode());
		String token = Json.parse(created.body()).get("token").asString();
		assertTrue(token.startsWith("las_"));
		String bearer = "Bearer " + token;
		
		assertEquals(200, this.send("GET", "/api/users", bearer, null).statusCode(), "a session has the rights of the password");
		assertEquals(403, this.send("POST", "/api/session", bearer, "{}").statusCode(), "a session can not extend itself");
		assertEquals(204, this.send("DELETE", "/api/session", bearer, null).statusCode());
		assertEquals(401, this.send("GET", "/api/me", bearer, null).statusCode());
	}
	
	@Test
	void webUiSessionIsHttpOnlyCookie() throws Exception {
		Map<String, String> ui = Map.of("X-Requested-With", "XMLHttpRequest");
		HttpResponse<String> created = this.sendWith("POST", "/api/session", basic("dev", "developer-pass-1"), "{\"remember\":true}", ui);
		assertEquals(201, created.statusCode(), created.body());
		assertTrue(Json.parse(created.body()).get("token").isNull(), "the web ui never sees the session token");
		String setCookie = created.headers().firstValue("Set-Cookie").orElseThrow();
		assertTrue(setCookie.startsWith("las_session=las_"), setCookie);
		assertTrue(setCookie.contains("HttpOnly") && setCookie.contains("SameSite=Strict") && setCookie.contains("Path=/") && setCookie.contains("Max-Age="), setCookie);
		String cookie = setCookie.substring(0, setCookie.indexOf(';'));
		
		Map<String, String> withCookie = Map.of("X-Requested-With", "XMLHttpRequest", "Cookie", cookie);
		HttpResponse<String> me = this.sendWith("GET", "/api/me", null, null, withCookie);
		assertEquals(200, me.statusCode(), me.body());
		assertEquals("dev", Json.parse(me.body()).get("username").asString());
		assertEquals(401, this.sendWith("GET", "/api/me", null, null, Map.of("Cookie", cookie)).statusCode(), "without the header of the web ui the cookie is ignored (CSRF)");
		
		HttpResponse<String> deleted = this.sendWith("DELETE", "/api/session", null, null, withCookie);
		assertEquals(204, deleted.statusCode());
		assertTrue(deleted.headers().firstValue("Set-Cookie").orElseThrow().contains("Max-Age=0"));
		HttpResponse<String> expired = this.sendWith("GET", "/api/me", null, null, withCookie);
		assertEquals(401, expired.statusCode(), "a revoked session cookie is anonymous");
		assertTrue(expired.headers().firstValue("Set-Cookie").orElseThrow().contains("Max-Age=0"), "a revoked session cookie is removed");
		
		HttpResponse<String> api = this.send("POST", "/api/session", basic("dev", "developer-pass-1"), "{}");
		assertTrue(Json.parse(api.body()).get("token").asString().startsWith("las_"), "other clients still get the token");
		assertTrue(api.headers().firstValue("Set-Cookie").isEmpty());
	}
	
	@Test
	void credentialsAreEncryptedAtRest() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"encrypted-remote\",\"type\":\"generic\",\"remote\":{\"url\":\"https://example.com/files\",\"username\":\"user\",\"password\":\"upstream-secret-1\"}}").statusCode());
		assertEquals(201, this.send("POST", "/api/webhooks", admin, "{\"url\":\"https://example.com/hook\",\"secret\":\"webhook-secret-1\"}").statusCode());
		try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())) {
			try (ResultSet result = connection.createStatement().executeQuery("SELECT password FROM remote_repositories WHERE repository = (SELECT id FROM repositories WHERE name = 'encrypted-remote')")) {
				assertTrue(result.next());
				assertTrue(result.getString(1).startsWith("v1:") && !result.getString(1).contains("upstream-secret-1"), result.getString(1));
			}
			try (ResultSet result = connection.createStatement().executeQuery("SELECT secret FROM webhooks WHERE url = 'https://example.com/hook'")) {
				assertTrue(result.next());
				assertTrue(result.getString(1).startsWith("v1:") && !result.getString(1).contains("webhook-secret-1"), result.getString(1));
			}
		}
		assertEquals("upstream-secret-1", this.server.services().repositories().remoteConfig(Objects.requireNonNull(this.server.services().repositories().resolve("encrypted-remote")).id()).password());
		assertEquals(0, this.server.services().repositories().sealCredentials(), "nothing is left to encrypt");
	}
	
	@Test
	void registrySessionsAreBounded() throws Exception {
		this.send("POST", "/api/users", basic("admin", ADMIN_PASSWORD), "{\"username\":\"registry\",\"password\":\"registry-pass-1\"}");
		for (int i = 0; i < 55; i++) {
			assertEquals(200, this.send("GET", "/v2/token?service=LArtifactory", basic("registry", "registry-pass-1"), null).statusCode());
		}
		try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
			 ResultSet result = connection.createStatement().executeQuery("SELECT count(*) FROM sessions WHERE username = 'registry'")) {
			assertTrue(result.next());
			assertEquals(50, result.getInt(1));
		}
	}
	
	@Test
	void tokensCanNotManageTokens() throws Exception {
		String token = this.createToken(basic("dev", "developer-pass-1"));
		assertEquals(403, this.send("POST", "/api/tokens", basic("__token__", token), "{\"name\":\"forever\"}").statusCode());
		assertEquals(403, this.send("GET", "/api/tokens", "Bearer " + token, null).statusCode());
		assertEquals(200, this.send("GET", "/api/me", "Bearer " + token, null).statusCode());
	}
	
	@Test
	void failedLoginsAreThrottled() throws Exception {
		this.send("POST", "/api/users", basic("admin", ADMIN_PASSWORD), "{\"username\":\"victim\",\"password\":\"victim-password-1\"}");
		for (int i = 0; i < 3; i++) {
			assertEquals(401, this.send("GET", "/api/me", basic("victim", "wrong-password-" + i), null).statusCode());
		}
		HttpResponse<String> locked = this.send("GET", "/api/me", basic("victim", "victim-password-1"), null);
		assertEquals(429, locked.statusCode());
		assertTrue(locked.headers().firstValue("Retry-After").isPresent());
	}
	
	@Test
	void lastAdministratorCanNotBeDemoted() throws Exception {
		assertEquals(200, this.send("PATCH", "/api/users/second-admin", basic("admin", ADMIN_PASSWORD), "{\"admin\":false}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/users/admin", basic("admin", ADMIN_PASSWORD), "{\"admin\":false}").statusCode());
		assertEquals(200, this.send("PATCH", "/api/users/second-admin", basic("admin", ADMIN_PASSWORD), "{\"admin\":true}").statusCode());
	}
	
	@Test
	void unauthenticatedBodiesAreLimited() throws Exception {
		String body = "{\"name\":\"dev\",\"password\":\"" + "x".repeat(2 * 1024 * 1024) + "\"}";
		assertEquals(413, this.send("PUT", "/npm/npm/-/user/org.couchdb.user:dev", null, body).statusCode());
		assertEquals(413, this.send("POST", "/api/users", basic("admin", ADMIN_PASSWORD), body).statusCode());
	}
	
	@Test
	void largeUploadsAreStreamed() throws Exception {
		byte[] data = new byte[3 * 1024 * 1024];
		new Random(1).nextBytes(data);
		HttpResponse<String> upload = this.client.send(HttpRequest.newBuilder(URI.create(this.base + "/generic/files/large.bin"))
			.header("Authorization", basic("admin", ADMIN_PASSWORD))
			.PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build(), HttpResponse.BodyHandlers.ofString());
		assertEquals(201, upload.statusCode());
		HttpResponse<byte[]> download = this.client.send(HttpRequest.newBuilder(URI.create(this.base + "/generic/files/large.bin"))
			.header("Authorization", basic("admin", ADMIN_PASSWORD)).build(), HttpResponse.BodyHandlers.ofByteArray());
		assertArrayEquals(data, download.body());
	}
	
	@Test
	void parallelUploadsOfOneMavenVersionSucceed() throws Exception {
		List<Callable<Integer>> uploads = new ArrayList<>();
		for (String file : List.of("lib-1.0.jar", "lib-1.0.pom", "lib-1.0-sources.jar", "lib-1.0-javadoc.jar", "lib-1.0.module", "lib-1.0-tests.jar")) {
			uploads.add(() -> this.send("PUT", "/maven/maven/net/example/lib/1.0/" + file, basic("admin", ADMIN_PASSWORD), file).statusCode());
		}
		try (ExecutorService executor = Executors.newFixedThreadPool(uploads.size())) {
			for (Future<Integer> result : executor.invokeAll(uploads)) {
				assertEquals(201, result.get());
			}
		}
		JsonNode packages = Json.parse(this.send("GET", "/api/repositories/maven/maven/packages?q=net.example:lib", basic("admin", ADMIN_PASSWORD), null).body());
		assertEquals(1, packages.size());
		assertEquals(1, packages.get(0).get("versions").size());
	}
	
	@Test
	void concurrentNpmPublishOfOneVersionConflicts() throws Exception {
		String body = npmPublishBody("race", "1.0.0");
		List<Callable<Integer>> publishes = new ArrayList<>();
		for (int i = 0; i < 4; i++) {
			publishes.add(() -> this.send("PUT", "/npm/npm/race", basic("admin", ADMIN_PASSWORD), body).statusCode());
		}
		List<Integer> statuses = new ArrayList<>();
		try (ExecutorService executor = Executors.newFixedThreadPool(publishes.size())) {
			for (Future<Integer> result : executor.invokeAll(publishes)) {
				statuses.add(result.get());
			}
		}
		assertEquals(1, statuses.stream().filter(status -> status == 201).count(), statuses.toString());
		assertTrue(statuses.stream().allMatch(status -> status == 201 || status == 403), statuses.toString());
		
		JsonNode packument = Json.parse(this.send("GET", "/npm/npm/race", basic("admin", ADMIN_PASSWORD), null).body());
		assertEquals("1.0.0", packument.get("dist-tags").get("latest").asString());
	}
	
	@Test
	void npmPublishLargerThanBufferedLimitIsRejected() throws Exception {
		String body = npmPublishBody("huge", "1.0.0", 5 * 1024 * 1024);
		assertEquals(413, this.send("PUT", "/npm/npm/huge", basic("admin", ADMIN_PASSWORD), body).statusCode());
	}
	
	@Test
	void listsArePaged() throws Exception {
		for (int i = 0; i < 5; i++) {
			assertEquals(201, this.send("PUT", "/generic/files/paged/file-" + i + ".txt", basic("admin", ADMIN_PASSWORD), "content " + i).statusCode());
		}
		assertEquals(201, this.send("PUT", "/generic/files/pagedXother.txt", basic("admin", ADMIN_PASSWORD), "other").statusCode());
		HttpResponse<String> page = this.send("GET", "/api/repositories/generic/files/files?prefix=paged/&offset=1&limit=2", basic("admin", ADMIN_PASSWORD), null);
		assertEquals("5", page.headers().firstValue("X-Total-Count").orElseThrow());
		JsonNode files = Json.parse(page.body());
		assertEquals(2, files.size());
		assertEquals("paged/file-1.txt", files.get(0).get("path").asString());
		
		HttpResponse<String> escaped = this.send("GET", "/api/repositories/generic/files/files?prefix=paged_", basic("admin", ADMIN_PASSWORD), null);
		assertEquals("0", escaped.headers().firstValue("X-Total-Count").orElseThrow(), "an underscore in the prefix must not act as a wildcard");
	}
	
	@Test
	void uiIsServedWithSecurityHeaders() throws Exception {
		HttpResponse<String> response = this.send("GET", "/ui/", null, null);
		assertTrue(response.headers().firstValue("Content-Security-Policy").orElse("").contains("frame-ancestors 'none'"), response.headers().toString());
		assertEquals("DENY", response.headers().firstValue("X-Frame-Options").orElse(""));
	}
	
	@Test
	void packageContentCanNotRunScript() throws Exception {
		assertEquals(201, this.send("PUT", "/generic/files/sandboxed/page.html", basic("admin", ADMIN_PASSWORD), "<script>alert(1)</script>").statusCode());
		HttpResponse<String> response = this.send("GET", "/generic/files/sandboxed/page.html", basic("admin", ADMIN_PASSWORD), null);
		assertTrue(response.headers().firstValue("Content-Security-Policy").orElse("").contains("sandbox"), response.headers().toString());
	}
	
	@Test
	void concurrentUploadsToAnImmutablePathConflict() throws Exception {
		List<Callable<Integer>> uploads = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			String content = "content " + i;
			uploads.add(() -> this.send("PUT", "/generic/files/immutable/race.txt", basic("admin", ADMIN_PASSWORD), content).statusCode());
		}
		List<Integer> statuses = new ArrayList<>();
		try (ExecutorService executor = Executors.newFixedThreadPool(uploads.size())) {
			for (Future<Integer> result : executor.invokeAll(uploads)) {
				statuses.add(result.get());
			}
		}
		assertEquals(1, statuses.stream().filter(status -> status == 201).count(), statuses.toString());
		assertTrue(statuses.stream().allMatch(status -> status == 201 || status == 409), statuses.toString());
		
		String stored = this.send("GET", "/generic/files/immutable/race.txt", basic("admin", ADMIN_PASSWORD), null).body();
		assertEquals(201, this.send("PUT", "/generic/files/immutable/race.txt", basic("admin", ADMIN_PASSWORD), stored).statusCode(), "an identical upload is accepted");
	}
	
	@Test
	void concurrentUploadsStayWithinTheStorageQuota() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"quota-race\",\"type\":\"generic\"}").statusCode());
		assertEquals(200, this.send("PATCH", "/api/repositories/generic/quota-race/settings", admin, "{\"storage.max-size\":3000}").statusCode());
		List<Callable<Integer>> uploads = new ArrayList<>();
		for (int i = 0; i < 10; i++) {
			String content = String.valueOf(i).repeat(1000);
			int index = i;
			uploads.add(() -> this.send("PUT", "/generic/quota-race/file-" + index + ".txt", admin, content).statusCode());
		}
		List<Integer> statuses = new ArrayList<>();
		try (ExecutorService executor = Executors.newFixedThreadPool(uploads.size())) {
			for (Future<Integer> result : executor.invokeAll(uploads)) {
				statuses.add(result.get());
			}
		}
		// The quota is checked one upload after another per repository, so exactly three files of 1000 bytes fit
		assertEquals(3, statuses.stream().filter(status -> status == 201).count(), statuses.toString());
		assertTrue(statuses.stream().allMatch(status -> status == 201 || status == 507), statuses.toString());
	}
	
	@Test
	void aLongJobDelaysNeitherOtherJobsNorInternalTasks() throws Exception {
		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch quick = new CountDownLatch(1);
		CountDownLatch internal = new CountDownLatch(2);
		// A scheduler of its own, so the test jobs, their settings and the internal task end with the test and do not stay in the server for the other tests
		var services = this.server.services();
		var scheduler = new net.luis.artifactory.scheduler.JobScheduler(services.database(), new net.luis.artifactory.settings.SettingsService(services.database()),
			new net.luis.artifactory.settings.RepositorySettingsService(services.database()), services.repositories());
		for (String name : List.of("test-long-1", "test-long-2")) {
			scheduler.register(net.luis.artifactory.scheduler.JobDefinition.builder(name, name, _ -> {
				release.await();
				return "released";
			}).enabled(false).build());
		}
		scheduler.register(net.luis.artifactory.scheduler.JobDefinition.builder("test-quick", "test-quick", _ -> {
			quick.countDown();
			return "quick";
		}).enabled(false).build());
		try {
			assertTrue(scheduler.runNow("test-long-1", "test"));
			assertTrue(scheduler.runNow("test-long-2", "test"));
			scheduler.every("test-internal", java.time.Duration.ofMillis(50), internal::countDown);
			assertTrue(scheduler.runNow("test-quick", "test"));
			assertTrue(quick.await(10, TimeUnit.SECONDS), "a job runs while two long jobs run");
			assertTrue(internal.await(10, TimeUnit.SECONDS), "an internal task runs while two long jobs run");
		} finally {
			release.countDown();
			scheduler.close();
		}
	}
	
	@Test
	void upstreamCredentialsDoNotFollowAnotherOrigin() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin,
			"{\"name\":\"moving-proxy\",\"type\":\"maven\",\"remote\":{\"url\":\"https://nexus.example.com/maven2\",\"username\":\"corp\",\"password\":\"corp-secret\"}}").statusCode());
		assertEquals(200, this.send("PATCH", "/api/repositories/maven/moving-proxy", admin, "{\"remote\":{\"url\":\"https://nexus.example.com/repository/maven2\"}}").statusCode());
		assertTrue(Json.parse(this.send("GET", "/api/repositories/maven/moving-proxy", admin, null).body()).get("remote").get("hasPassword").asBoolean(), "the same origin keeps the credentials");
		assertEquals(200, this.send("PATCH", "/api/repositories/maven/moving-proxy", admin, "{\"remote\":{\"url\":\"https://mirror.example.org/maven2\"}}").statusCode());
		assertFalse(Json.parse(this.send("GET", "/api/repositories/maven/moving-proxy", admin, null).body()).get("remote").get("hasPassword").asBoolean(), "another origin drops the credentials");
	}
	
	@Test
	void ownPasswordChangeRequiresCurrentPassword() throws Exception {
		this.send("POST", "/api/users", basic("admin", ADMIN_PASSWORD), "{\"username\":\"changer\",\"password\":\"changer-password-1\"}");
		String session = "Bearer " + Json.parse(this.send("POST", "/api/session", basic("changer", "changer-password-1"), "{}").body()).get("token").asString();
		
		assertEquals(403, this.send("PATCH", "/api/users/changer", session, "{\"password\":\"changer-password-2\"}").statusCode());
		assertEquals(403, this.send("PATCH", "/api/users/changer", session, "{\"password\":\"changer-password-2\",\"currentPassword\":\"wrong-password-1\"}").statusCode());
		assertEquals(200, this.send("PATCH", "/api/users/changer", session, "{\"password\":\"changer-password-2\",\"currentPassword\":\"changer-password-1\"}").statusCode());
		assertEquals(200, this.send("PATCH", "/api/users/changer", basic("admin", ADMIN_PASSWORD), "{\"password\":\"changer-password-3\"}").statusCode(), "an admin resets the password of another user");
	}
	
	@Test
	void directoryListingContainsDirectChildren() throws Exception {
		for (String path : List.of("listing/a.txt", "listing/sub/b.txt", "listing/sub/deeper/c.txt", "listing/other/d.txt")) {
			assertEquals(201, this.send("PUT", "/generic/files/" + path, basic("admin", ADMIN_PASSWORD), path).statusCode());
		}
		String html = this.send("GET", "/generic/files/listing/", basic("admin", ADMIN_PASSWORD), null).body();
		assertTrue(html.contains(">a.txt<") && html.contains(">sub/<") && html.contains(">other/<"), html);
		assertFalse(html.contains("b.txt") || html.contains("deeper"), html);
		assertEquals(404, this.send("GET", "/generic/files/listing/missing/", basic("admin", ADMIN_PASSWORD), null).statusCode());
	}
	
	@Test
	void invalidPathsAreRejected() throws Exception {
		assertEquals(400, this.send("PUT", "/generic/files/a%2F..%2Fb.txt", basic("admin", ADMIN_PASSWORD), "x").statusCode(), "an encoded slash can not hide a '..' segment");
		assertEquals(400, this.send("PUT", "/generic/files/" + "x".repeat(1100), basic("admin", ADMIN_PASSWORD), "x").statusCode(), "a path longer than the column is a bad request");
	}
	
	@Test
	void npmTagsOnlyPointToExistingVersions() throws Exception {
		String body = npmPublishBody("tagged", "1.0.0").replace("\"dist-tags\":{\"latest\":\"1.0.0\"}", "\"dist-tags\":{\"latest\":\"1.0.0\",\"beta\":\"9.9.9\"}");
		assertEquals(201, this.send("PUT", "/npm/npm/tagged", basic("admin", ADMIN_PASSWORD), body).statusCode());
		JsonNode tags = Json.parse(this.send("GET", "/npm/npm/tagged", basic("admin", ADMIN_PASSWORD), null).body()).get("dist-tags");
		assertEquals("1.0.0", tags.get("latest").asString());
		assertFalse(tags.has("beta"), tags.toString());
	}
	
	@Test
	void npmSearchFindsPackagesByNameAndDescription() throws Exception {
		assertEquals(201, this.send("PUT", "/npm/npm/findable-one", basic("admin", ADMIN_PASSWORD), npmPublishBody("findable-one", "1.0.0")).statusCode());
		String described = npmPublishBody("other-two", "1.0.0").replace("\"version\":\"1.0.0\"}", "\"version\":\"1.0.0\",\"description\":\"also findable\"}");
		assertEquals(201, this.send("PUT", "/npm/npm/other-two", basic("admin", ADMIN_PASSWORD), described).statusCode());
		JsonNode result = Json.parse(this.send("GET", "/npm/npm/-/v1/search?text=findable&size=1", basic("admin", ADMIN_PASSWORD), null).body());
		assertEquals(2, result.get("total").asInt(), result.toString());
		assertEquals(1, result.get("objects").size());
	}
	
	@Test
	void mavenMetadataListsEquivalentVersions() throws Exception {
		assertEquals(201, this.send("PUT", "/maven/maven/net/example/equal/1.0/equal-1.0.jar", basic("admin", ADMIN_PASSWORD), "a").statusCode());
		assertEquals(201, this.send("PUT", "/maven/maven/net/example/equal/1.0.0/equal-1.0.0.jar", basic("admin", ADMIN_PASSWORD), "b").statusCode());
		String metadata = this.send("GET", "/maven/maven/net/example/equal/maven-metadata.xml", basic("admin", ADMIN_PASSWORD), null).body();
		assertTrue(metadata.contains("<version>1.0</version>") && metadata.contains("<version>1.0.0</version>"), metadata);
	}
	
	@Test
	void cargoCrateNamesTreatDashAndUnderscoreAsEqual() throws Exception {
		assertEquals(200, this.cargoPublish("dash-crate").statusCode());
		HttpResponse<String> conflict = this.cargoPublish("dash_crate");
		assertEquals(400, conflict.statusCode(), conflict.body());
	}
	
	private HttpResponse<String> cargoPublish(String name) throws IOException, InterruptedException {
		byte[] json = ("{\"name\":\"" + name + "\",\"vers\":\"0.1.0\",\"deps\":[],\"features\":{}}").getBytes(StandardCharsets.UTF_8);
		byte[] crate = new byte[16];
		ByteBuffer body = ByteBuffer.allocate(8 + json.length + crate.length).order(ByteOrder.LITTLE_ENDIAN);
		body.putInt(json.length).put(json).putInt(crate.length).put(crate);
		return this.client.send(HttpRequest.newBuilder(URI.create(this.base + "/cargo/cargo/api/v1/crates/new"))
			.header("Authorization", basic("admin", ADMIN_PASSWORD))
			.PUT(HttpRequest.BodyPublishers.ofByteArray(body.array())).build(), HttpResponse.BodyHandlers.ofString());
	}
	
	@Test
	void ociPushAndPullImage() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		HttpResponse<String> ping = this.send("GET", "/v2/", null, null);
		assertEquals(401, ping.statusCode());
		assertEquals("registry/2.0", ping.headers().firstValue("Docker-Distribution-API-Version").orElse(null));
		assertEquals(200, this.send("GET", "/v2/", admin, null).statusCode());
		
		// Chunked upload of a layer: POST, PATCH, PUT with digest
		byte[] layer = "layer-content".getBytes(StandardCharsets.UTF_8);
		String layerDigest = sha256(layer);
		HttpResponse<String> start = this.send("POST", "/v2/oci/team/app/blobs/uploads/", admin, null);
		assertEquals(202, start.statusCode(), start.body());
		String location = start.headers().firstValue("Location").orElseThrow();
		HttpResponse<String> patch = this.sendBytes("PATCH", URI.create(location), admin, null, layer);
		assertEquals(202, patch.statusCode(), patch.body());
		assertEquals("0-" + (layer.length - 1), patch.headers().firstValue("Range").orElse(null));
		HttpResponse<String> wrong = this.sendBytes("PUT", URI.create(location + "?digest=" + sha256(new byte[1])), admin, null, new byte[0]);
		assertEquals(400, wrong.statusCode(), "the digest must match the content");
		
		start = this.send("POST", "/v2/oci/team/app/blobs/uploads/", admin, null);
		location = start.headers().firstValue("Location").orElseThrow();
		assertEquals(202, this.sendBytes("PATCH", URI.create(location), admin, null, layer).statusCode());
		HttpResponse<String> put = this.sendBytes("PUT", URI.create(location + "?digest=" + layerDigest), admin, null, new byte[0]);
		assertEquals(201, put.statusCode(), put.body());
		assertEquals(layerDigest, put.headers().firstValue("Docker-Content-Digest").orElse(null));
		
		// Monolithic upload of the config
		byte[] config = "{}".getBytes(StandardCharsets.UTF_8);
		String configDigest = sha256(config);
		assertEquals(201, this.sendBytes("POST", URI.create(this.base + "/v2/oci/team/app/blobs/uploads/?digest=" + configDigest), admin, null, config).statusCode());
		assertEquals(200, this.send("HEAD", "/v2/oci/team/app/blobs/" + configDigest, admin, null).statusCode());
		assertEquals(404, this.send("HEAD", "/v2/oci/team/app/blobs/" + sha256(new byte[2]), admin, null).statusCode());
		
		String manifest = "{\"schemaVersion\":2,\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\"," +
			"\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + configDigest + "\",\"size\":" + config.length + "}," +
			"\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar\",\"digest\":\"" + layerDigest + "\",\"size\":" + layer.length + "}]}";
		byte[] manifestBytes = manifest.getBytes(StandardCharsets.UTF_8);
		String manifestType = "application/vnd.oci.image.manifest.v1+json";
		HttpResponse<String> pushed = this.sendBytes("PUT", URI.create(this.base + "/v2/oci/team/app/manifests/1.0"), admin, manifestType, manifestBytes);
		assertEquals(201, pushed.statusCode(), pushed.body());
		assertEquals(sha256(manifestBytes), pushed.headers().firstValue("Docker-Content-Digest").orElse(null));
		
		String missing = manifest.replace(layerDigest, sha256(new byte[3]));
		assertEquals(400, this.sendBytes("PUT", URI.create(this.base + "/v2/oci/team/app/manifests/broken"), admin, manifestType, missing.getBytes(StandardCharsets.UTF_8)).statusCode(), "referenced blobs must exist");
		String other = manifest.replace("\"layers\"", "\"annotations\":{\"a\":\"b\"},\"layers\"");
		assertEquals(409, this.sendBytes("PUT", URI.create(this.base + "/v2/oci/team/app/manifests/1.0"), admin, manifestType, other.getBytes(StandardCharsets.UTF_8)).statusCode(), "tags are immutable without redeploy");
		
		HttpResponse<String> pulled = this.send("GET", "/v2/oci/team/app/manifests/1.0", admin, null);
		assertEquals(200, pulled.statusCode());
		assertEquals(manifest, pulled.body());
		assertEquals(manifestType, pulled.headers().firstValue("Content-Type").orElse(null));
		assertEquals("layer-content", this.send("GET", "/v2/oci/team/app/blobs/" + layerDigest, admin, null).body());
		assertEquals(manifest, this.send("GET", "/oci/oci/v2/team/app/manifests/" + sha256(manifestBytes), admin, null).body(), "the api is also served below the repository");
		
		JsonNode tags = Json.parse(this.send("GET", "/v2/oci/team/app/tags/list", admin, null).body());
		assertEquals("oci/team/app", tags.get("name").asString());
		assertEquals("1.0", tags.get("tags").get(0).asString());
		JsonNode catalog = Json.parse(this.send("GET", "/v2/_catalog", admin, null).body());
		assertTrue(catalog.get("repositories").toString().contains("oci/team/app"), catalog.toString());
		
		assertEquals(202, this.send("DELETE", "/v2/oci/team/app/manifests/" + sha256(manifestBytes), admin, null).statusCode());
		assertEquals(404, this.send("GET", "/v2/oci/team/app/manifests/1.0", admin, null).statusCode(), "deleting a manifest removes its tags");
	}
	
	@Test
	void ociMutableTagsCanBeMovedWithoutRedeploys() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(400, this.send("POST", "/api/repositories", admin, "{\"name\":\"maven-tags\",\"type\":\"maven\",\"mutableTags\":[\"latest\"]}").statusCode(), "only oci has tags");
		assertEquals(400, this.send("POST", "/api/repositories", admin, "{\"name\":\"oci-bad-tags\",\"type\":\"oci\",\"mutableTags\":[\"team/latest\"]}").statusCode(), "a pattern must fit a tag");
		HttpResponse<String> created = this.send("POST", "/api/repositories", admin, "{\"name\":\"oci-tags\",\"type\":\"oci\",\"mutableTags\":[\" latest \",\"*-dev\",\"latest\"]}");
		assertEquals(201, created.statusCode(), created.body());
		assertEquals("[\"latest\",\"*-dev\"]", Json.parse(created.body()).get("mutableTags").toString());
		
		byte[] config = "{}".getBytes(StandardCharsets.UTF_8);
		String configDigest = sha256(config);
		assertEquals(201, this.sendBytes("POST", URI.create(this.base + "/v2/oci-tags/app/blobs/uploads/?digest=" + configDigest), admin, null, config).statusCode());
		String manifestType = "application/vnd.oci.image.manifest.v1+json";
		String first = "{\"schemaVersion\":2,\"mediaType\":\"" + manifestType + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + configDigest + "\",\"size\":" + config.length + "},\"layers\":[]}";
		String second = first.replace("\"layers\"", "\"annotations\":{\"build\":\"2\"},\"layers\"");
		List<String> tagged = new java.util.concurrent.CopyOnWriteArrayList<>();
		this.server.services().webhooks().onEvent(event -> {
			if ("package.tagged".equals(event.type()) && "oci-tags".equals(event.repository())) {
				tagged.add(event.target() + " " + event.values().get("package").asString() + " " + event.values().get("tag").asString() + " " + event.values().get("digest").asString() + " " + event.values().get("actor").asString());
			}
		});
		for (String tag : List.of("latest", "1.0", "feature-dev")) {
			assertEquals(201, this.sendBytes("PUT", URI.create(this.base + "/v2/oci-tags/app/manifests/" + tag), admin, manifestType, first.getBytes(StandardCharsets.UTF_8)).statusCode());
		}
		assertEquals(201, this.sendBytes("PUT", URI.create(this.base + "/v2/oci-tags/app/manifests/latest"), admin, manifestType, second.getBytes(StandardCharsets.UTF_8)).statusCode(), "latest is mutable");
		assertEquals(201, this.sendBytes("PUT", URI.create(this.base + "/v2/oci-tags/app/manifests/feature-dev"), admin, manifestType, second.getBytes(StandardCharsets.UTF_8)).statusCode(), "*-dev is mutable");
		assertEquals(409, this.sendBytes("PUT", URI.create(this.base + "/v2/oci-tags/app/manifests/1.0"), admin, manifestType, second.getBytes(StandardCharsets.UTF_8)).statusCode(), "release tags stay immutable");
		// The same manifest again, a push by digest and a signature tag are no new release, the refused tag was rolled back
		String firstDigest = sha256(first.getBytes(StandardCharsets.UTF_8));
		String secondDigest = sha256(second.getBytes(StandardCharsets.UTF_8));
		for (String reference : List.of("1.0", firstDigest, firstDigest.replace(':', '-') + ".sig")) {
			assertEquals(201, this.sendBytes("PUT", URI.create(this.base + "/v2/oci-tags/app/manifests/" + reference), admin, manifestType, first.getBytes(StandardCharsets.UTF_8)).statusCode(), reference);
		}
		assertEquals(List.of(
			"app:latest app latest " + firstDigest + " admin",
			"app:1.0 app 1.0 " + firstDigest + " admin",
			"app:feature-dev app feature-dev " + firstDigest + " admin",
			"app:latest app latest " + secondDigest + " admin",
			"app:feature-dev app feature-dev " + secondDigest + " admin"
		), List.copyOf(tagged));
		assertEquals(second, this.send("GET", "/v2/oci-tags/app/manifests/latest", admin, null).body());
		assertEquals(first, this.send("GET", "/v2/oci-tags/app/manifests/1.0", admin, null).body());
		
		// Removing the patterns makes latest immutable again, omitting them keeps them
		assertEquals(200, this.send("PATCH", "/api/repositories/oci/oci-tags", admin, "{\"description\":\"tags\"}").statusCode());
		assertEquals("[\"latest\",\"*-dev\"]", Json.parse(this.send("GET", "/api/repositories/oci/oci-tags", admin, null).body()).get("mutableTags").toString());
		assertEquals(200, this.send("PATCH", "/api/repositories/oci/oci-tags", admin, "{\"mutableTags\":[]}").statusCode());
		assertEquals("[]", Json.parse(this.send("GET", "/api/repositories/oci/oci-tags", admin, null).body()).get("mutableTags").toString());
		assertEquals(409, this.sendBytes("PUT", URI.create(this.base + "/v2/oci-tags/app/manifests/latest"), admin, manifestType, first.getBytes(StandardCharsets.UTF_8)).statusCode());
	}
	
	@Test
	void concurrentPushesOfAnImmutableTagConflict() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"oci-race\",\"type\":\"oci\"}").statusCode());
		byte[] config = "{}".getBytes(StandardCharsets.UTF_8);
		String configDigest = sha256(config);
		assertEquals(201, this.sendBytes("POST", URI.create(this.base + "/v2/oci-race/app/blobs/uploads/?digest=" + configDigest), admin, null, config).statusCode());
		String manifestType = "application/vnd.oci.image.manifest.v1+json";
		List<Callable<Integer>> pushes = new ArrayList<>();
		for (int i = 0; i < 6; i++) {
			byte[] manifest = ("{\"schemaVersion\":2,\"mediaType\":\"" + manifestType + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + configDigest
				+ "\",\"size\":" + config.length + "},\"annotations\":{\"build\":\"" + i + "\"},\"layers\":[]}").getBytes(StandardCharsets.UTF_8);
			pushes.add(() -> this.sendBytes("PUT", URI.create(this.base + "/v2/oci-race/app/manifests/1.2.3"), admin, manifestType, manifest).statusCode());
		}
		List<Integer> statuses = new ArrayList<>();
		try (ExecutorService executor = Executors.newFixedThreadPool(pushes.size())) {
			for (Future<Integer> result : executor.invokeAll(pushes)) {
				statuses.add(result.get());
			}
		}
		// The tag is checked and moved in one transaction, only one push of the released tag wins
		assertEquals(1, statuses.stream().filter(status -> status == 201).count(), statuses.toString());
		assertTrue(statuses.stream().allMatch(status -> status == 201 || status == 409), statuses.toString());
	}
	
	@Test
	void ociTokenFlowAllowsAnonymousPullFromPublicRepositories() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"oci-public\",\"type\":\"oci\",\"publicRead\":true}").statusCode());
		byte[] config = "{}".getBytes(StandardCharsets.UTF_8);
		String configDigest = sha256(config);
		assertEquals(201, this.sendBytes("POST", URI.create(this.base + "/v2/oci-public/app/blobs/uploads/?digest=" + configDigest), admin, null, config).statusCode());
		String manifest = "{\"schemaVersion\":2,\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + configDigest + "\",\"size\":2},\"layers\":[]}";
		assertEquals(201, this.sendBytes("PUT", URI.create(this.base + "/v2/oci-public/app/manifests/1.0"), admin, "application/vnd.oci.image.manifest.v1+json", manifest.getBytes(StandardCharsets.UTF_8)).statusCode());
		
		HttpResponse<String> ping = this.send("GET", "/v2/", null, null);
		assertEquals(401, ping.statusCode());
		String challenge = ping.headers().firstValue("WWW-Authenticate").orElse("");
		assertTrue(challenge.startsWith("Bearer realm=\"" + this.base + "/v2/token\""), challenge);
		assertEquals("UNAUTHORIZED", Json.parse(ping.body()).get("errors").get(0).get("code").asString());
		
		String anonymous = Json.parse(this.send("GET", "/v2/token?service=LArtifactory&scope=repository:oci-public/app:pull", null, null).body()).get("token").asString();
		assertEquals(200, this.send("GET", "/v2/oci-public/app/manifests/1.0", "Bearer " + anonymous, null).statusCode(), "anonymous tokens read public repositories");
		assertEquals(401, this.send("GET", "/v2/oci/team/app/tags/list", "Bearer " + anonymous, null).statusCode(), "anonymous tokens do not read private repositories");
		
		JsonNode token = Json.parse(this.send("GET", "/v2/token?service=LArtifactory", admin, null).body());
		assertTrue(token.get("token").asString().startsWith("las_"), "a password is exchanged for a session");
		assertTrue(token.get("expires_in").asLong() > 0);
		assertEquals(200, this.send("GET", "/v2/", "Bearer " + token.get("token").asString(), null).statusCode());
		assertEquals(401, this.send("GET", "/v2/token", basic("admin", "wrong-password"), null).statusCode());
		
		HttpResponse<String> referrers = this.send("GET", "/v2/oci-public/app/referrers/" + sha256(manifest.getBytes(StandardCharsets.UTF_8)), admin, null);
		assertEquals("application/vnd.oci.image.index.v1+json", referrers.headers().firstValue("Content-Type").orElse(null));
		HttpResponse<String> referenced = this.send("DELETE", "/v2/oci-public/app/blobs/" + configDigest, admin, null);
		assertEquals(409, referenced.statusCode(), "a referenced blob is not deleted");
		assertEquals("DENIED", Json.parse(referenced.body()).get("errors").get(0).get("code").asString());
	}
	
	@Test
	void virtualMavenRepositoryServesMergedMetadataAndChecksums() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"maven-second\",\"type\":\"maven\"}").statusCode());
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"maven-group\",\"type\":\"maven\",\"members\":[\"maven\",\"maven-second\"]}").statusCode());
		assertEquals(201, this.send("PUT", "/maven/maven/net/example/merged/1.0/merged-1.0.jar", admin, "a").statusCode());
		assertEquals(201, this.send("PUT", "/maven/maven-second/net/example/merged/2.0/merged-2.0.jar", admin, "b").statusCode());
		assertEquals(201, this.send("PUT", "/maven/maven-second/net/example/merged/3.0-SNAPSHOT/merged-3.0-20250101.120000-1.jar", admin, "c").statusCode());
		
		HttpResponse<String> metadata = this.send("GET", "/maven/maven-group/net/example/merged/maven-metadata.xml", admin, null);
		assertEquals(200, metadata.statusCode());
		assertTrue(metadata.body().contains("<version>1.0</version>") && metadata.body().contains("<version>2.0</version>"), metadata.body());
		assertTrue(metadata.body().contains("<release>2.0</release>"), metadata.body());
		assertEquals(200, this.send("GET", "/maven/maven-group/net/example/merged/maven-metadata.xml.sha1", admin, null).statusCode());
		assertEquals(200, this.send("GET", "/maven/maven-group/net/example/merged/1.0/merged-1.0.jar.sha1", admin, null).statusCode());
		assertEquals("c", this.send("GET", "/maven/maven-group/net/example/merged/3.0-SNAPSHOT/merged-3.0-SNAPSHOT.jar", admin, null).body());
	}
	
	@Test
	void genericRepositoryStoresChecksumFilesAsContent() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("PUT", "/generic/files/sums/file", admin, "content").statusCode());
		assertEquals(404, this.send("GET", "/generic/files/sums/file.md5", admin, null).statusCode(), "no sidecar is computed");
		assertEquals(201, this.send("PUT", "/generic/files/sums/file.sha256", admin, "SHA256 (file) = abc\nSHA256 (other) = def").statusCode());
		assertEquals("SHA256 (file) = abc\nSHA256 (other) = def", this.send("GET", "/generic/files/sums/file.sha256", admin, null).body());
	}
	
	@Test
	void downloadsHaveValidDatesRangesAndDirectoryRedirects() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("PUT", "/generic/files/ranges/data.txt", admin, "0123456789").statusCode());
		HttpResponse<String> download = this.sendHeaders("GET", "/generic/files/ranges/data.txt", Map.of("Authorization", admin));
		String lastModified = download.headers().firstValue("Last-Modified").orElse("");
		assertTrue(lastModified.matches("[A-Z][a-z]{2}, \\d{2} [A-Z][a-z]{2} \\d{4} \\d{2}:\\d{2}:\\d{2} GMT"), lastModified);
		
		assertEquals("234", this.sendHeaders("GET", "/generic/files/ranges/data.txt", Map.of("Authorization", admin, "Range", "bytes=2-4")).body());
		HttpResponse<String> unsatisfiable = this.sendHeaders("GET", "/generic/files/ranges/data.txt", Map.of("Authorization", admin, "Range", "bytes=10-"));
		assertEquals(416, unsatisfiable.statusCode());
		assertEquals("bytes */10", unsatisfiable.headers().firstValue("Content-Range").orElse(null));
		
		HttpResponse<String> directory = this.sendHeaders("GET", "/generic/files/ranges", Map.of("Authorization", admin));
		assertEquals(301, directory.statusCode());
		assertEquals("ranges/", directory.headers().firstValue("Location").orElse(null));
	}
	
	@Test
	void npmRejectsInvalidVersionsAndRepublishes() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(400, this.send("PUT", "/npm/npm/bad-version", admin, npmPublishBody("bad-version", "latest")).statusCode());
		assertEquals(400, this.send("PUT", "/npm/npm/bad-version", admin, npmPublishBody("bad-version", "1.0")).statusCode());
		String otherName = npmPublishBody("bad-version", "1.0.0").replace("{\"name\":\"bad-version\",\"version\"", "{\"name\":\"other\",\"version\"");
		assertEquals(400, this.send("PUT", "/npm/npm/bad-version", admin, otherName).statusCode(), "the manifest must name the package");
		assertEquals(201, this.send("PUT", "/npm/npm/republished", admin, npmPublishBody("republished", "1.0.0")).statusCode());
		assertEquals(403, this.send("PUT", "/npm/npm/republished", admin, npmPublishBody("republished", "1.0.0")).statusCode());
		assertEquals(400, this.send("POST", "/api/repositories", admin, "{\"name\":\"npm-redeploy\",\"type\":\"npm\",\"allowRedeploy\":true}").statusCode());
	}
	
	@Test
	void virtualRepositoryOnlyServesReadableMembers() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"private-member\",\"type\":\"generic\"}").statusCode());
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"public-group\",\"type\":\"generic\",\"publicRead\":true,\"members\":[\"private-member\"]}").statusCode());
		assertEquals(201, this.send("PUT", "/generic/private-member/secret.txt", admin, "secret").statusCode());
		assertEquals(404, this.send("GET", "/generic/public-group/secret.txt", null, null).statusCode(), "a public virtual repository does not publish a private member");
		assertEquals("secret", this.send("GET", "/generic/public-group/secret.txt", admin, null).body(), "a reader of the member resolves it through the group");
	}
	
	@Test
	void virtualRepositoryStaysVirtualWithoutMembers() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"only-member\",\"type\":\"generic\"}").statusCode());
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"lonely-group\",\"type\":\"generic\",\"members\":[\"only-member\"]}").statusCode());
		assertEquals(204, this.send("DELETE", "/api/repositories/generic/only-member", admin, null).statusCode());
		assertEquals("VIRTUAL", Json.parse(this.send("GET", "/api/repositories/generic/lonely-group", admin, null).body()).get("kind").asString());
		assertEquals(405, this.send("PUT", "/generic/lonely-group/file.txt", admin, "x").statusCode(), "a virtual repository never accepts uploads");
	}
	
	@Test
	void rejectedRepositoryUpdateChangesNothing() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"unchanged\",\"type\":\"generic\",\"description\":\"before\"}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/repositories/generic/unchanged", admin, "{\"description\":\"after\",\"publicRead\":true,\"members\":[\"files\"]}").statusCode());
		JsonNode repository = Json.parse(this.send("GET", "/api/repositories/generic/unchanged", admin, null).body());
		assertEquals("before", repository.get("description").asString());
		assertFalse(repository.get("publicRead").asBoolean());
	}
	
	@Test
	void remoteUpdateKeepsOmittedFields() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"upstream\",\"type\":\"generic\",\"remote\":{\"url\":\"https://example.invalid/repo\",\"cacheEnabled\":true,\"username\":\"u\",\"password\":\"p\"}}").statusCode());
		assertEquals(200, this.send("PATCH", "/api/repositories/generic/upstream", admin, "{\"remote\":{\"url\":\"https://example.invalid/other\"}}").statusCode());
		JsonNode remote = Json.parse(this.send("GET", "/api/repositories/generic/upstream", admin, null).body()).get("remote");
		assertEquals("https://example.invalid/other", remote.get("url").asString());
		assertTrue(remote.get("cacheEnabled").asBoolean());
		assertEquals("u", remote.get("username").asString());
		assertTrue(remote.get("hasPassword").asBoolean());
	}
	
	@Test
	void tokenSessionsAreRestricted() throws Exception {
		JsonNode token0 = Json.parse(this.send("POST", "/api/tokens", basic("admin", ADMIN_PASSWORD), "{\"name\":\"ui\",\"level\":\"WRITE\"}").body());
		String token = token0.get("token").asString();
		String id = token0.get("id").asString();
		HttpResponse<String> created = this.send("POST", "/api/session", basic("__token__", token), "{}");
		assertEquals(201, created.statusCode(), created.body());
		String session = "Bearer " + Json.parse(created.body()).get("token").asString();
		JsonNode me = Json.parse(this.send("GET", "/api/me", session, null).body());
		assertEquals("WRITE", me.get("tokenLevel").asString(), "a token session keeps the level of the token");
		assertEquals(403, this.send("GET", "/api/users", session, null).statusCode(), "a token session of an administrator does not administer");
		assertEquals(403, this.send("GET", "/api/tokens", session, null).statusCode());
		
		assertEquals(204, this.send("DELETE", "/api/tokens/" + id, basic("admin", ADMIN_PASSWORD), null).statusCode());
		assertEquals(401, this.send("GET", "/api/me", session, null).statusCode(), "revoking the token ends its sessions");
	}
	
	@Test
	void registrySessionsDoNotAdminister() throws Exception {
		String token = Json.parse(this.send("GET", "/v2/token?service=LArtifactory", basic("admin", ADMIN_PASSWORD), null).body()).get("token").asString();
		assertEquals(403, this.send("GET", "/api/users", "Bearer " + token, null).statusCode());
	}
	
	@Test
	void managementErrorsAreJson() throws Exception {
		HttpResponse<String> missing = this.send("GET", "/api/repositories/maven/does-not-exist", basic("admin", ADMIN_PASSWORD), null);
		assertEquals(404, missing.statusCode());
		assertTrue(missing.headers().firstValue("Content-Type").orElse("").startsWith("application/json"), missing.headers().toString());
		assertTrue(Json.parse(missing.body()).get("error").asString().contains("does-not-exist"));
		assertTrue(this.send("GET", "/generic/files/does-not-exist.txt", basic("admin", ADMIN_PASSWORD), null).headers().firstValue("Content-Type").orElse("").startsWith("text/plain"));
	}
	
	@Test
	void usernamesDifferingOnlyByCaseAreRejected() throws Exception {
		assertEquals(409, this.send("POST", "/api/users", basic("admin", ADMIN_PASSWORD), "{\"username\":\"Dev\",\"password\":\"developer-pass-1\"}").statusCode());
	}
	
	@Test
	void tokensDefaultToRead() throws Exception {
		HttpResponse<String> response = this.send("POST", "/api/tokens", basic("dev", "developer-pass-1"), "{\"name\":\"default\"}");
		assertEquals("READ", Json.parse(response.body()).get("level").asString());
	}
	
	@Test
	void browseEndpointsAggregateOnTheServer() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"browse\",\"type\":\"generic\"}").statusCode());
		assertEquals(201, this.send("PUT", "/generic/browse/a/one.txt", admin, "1").statusCode());
		assertEquals(201, this.send("PUT", "/generic/browse/a/b/two.txt", admin, "22").statusCode());
		assertEquals(201, this.send("PUT", "/npm/npm/browsed", admin, npmPublishBody("browsed", "1.0.0")).statusCode());
		
		JsonNode summary = Json.parse(this.send("GET", "/api/summary?repository=browse", admin, null).body());
		JsonNode repository = summary.get("repositories").get(0);
		assertEquals(2, repository.get("files").asLong());
		assertEquals(3, repository.get("size").asLong());
		JsonNode all = Json.parse(this.send("GET", "/api/summary", admin, null).body());
		assertFalse(all.get("activity").isEmpty());
		assertFalse(all.get("recent").isEmpty());
		
		HttpResponse<String> packages = this.send("GET", "/api/packages?type=npm&q=browsed", admin, null);
		assertEquals("1", packages.headers().firstValue("X-Total-Count").orElse(null), packages.body());
		assertEquals("browsed", Json.parse(packages.body()).get(0).get("name").asString());
		
		HttpResponse<String> files = this.send("GET", "/api/files?repository=browse&sort=size&limit=1", admin, null);
		assertEquals("2", files.headers().firstValue("X-Total-Count").orElse(null));
		assertEquals("a/b/two.txt", Json.parse(files.body()).get(0).get("path").asString());
		
		JsonNode tree = Json.parse(this.send("GET", "/api/repositories/generic/browse/tree?prefix=a/", admin, null).body());
		assertEquals("b", tree.get("folders").get(0).asString());
		assertEquals("a/one.txt", tree.get("files").get(0).get("path").asString());
		
		JsonNode pkg = Json.parse(this.send("GET", "/api/repositories/npm/npm/packages/browsed", admin, null).body());
		assertEquals(1, pkg.get("files").size());
		assertEquals("browsed", Json.parse(this.send("GET", "/api/search?q=rowse", admin, null).body()).get(0).get("name").asString());
		assertEquals(0, Json.parse(this.send("GET", "/api/search?q=browsed", null, null).body()).size(), "anonymous callers only search public repositories");
	}
	
	@Test
	void auditIsPagedInTheDatabase() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		HttpResponse<String> first = this.send("GET", "/api/audit?limit=2", admin, null);
		long total = Long.parseLong(first.headers().firstValue("X-Total-Count").orElseThrow());
		assertTrue(total > 2, first.body());
		JsonNode page = Json.parse(first.body());
		JsonNode second = Json.parse(this.send("GET", "/api/audit?limit=2&offset=2", admin, null).body());
		assertTrue(page.get(0).get("timestamp").asString().compareTo(page.get(1).get("timestamp").asString()) >= 0, "newest first");
		assertNotEquals(page.get(1).get("id").asString(), second.get(0).get("id").asString());
		assertEquals(400, this.send("GET", "/api/audit?limit=many", admin, null).statusCode());
	}
	
	@Test
	void repositoryResponseCarriesTheAccessLevel() throws Exception {
		this.send("PUT", "/api/permissions", basic("admin", ADMIN_PASSWORD), "{\"repository\":\"files\",\"username\":\"dev\",\"level\":\"WRITE\"}");
		assertEquals("WRITE", Json.parse(this.send("GET", "/api/repositories/generic/files", basic("dev", "developer-pass-1"), null).body()).get("access").asString());
		assertEquals("DELETE", Json.parse(this.send("GET", "/api/repositories/generic/files", basic("admin", ADMIN_PASSWORD), null).body()).get("access").asString());
	}
	
	@Test
	void settingsAreChangedByAdministratorsAndAudited() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(403, this.send("GET", "/api/settings", basic("dev", "developer-pass-1"), null).statusCode());
		JsonNode settings = Json.parse(this.send("GET", "/api/settings", admin, null).body());
		Map<String, JsonNode> byKey = new HashMap<>();
		settings.forEach(setting -> byKey.put(setting.get("key").asString(), setting));
		assertTrue(byKey.containsKey("downloads.statistics"), byKey.keySet().toString());
		assertEquals(60, byKey.get("jobs.maintenance.interval").get("defaultValue").asLong(), "the interval defaults to the environment variable");
		assertEquals("minutes", byKey.get("jobs.maintenance.interval").get("unit").asString());
		
		assertEquals(400, this.send("PATCH", "/api/settings", admin, "{\"jobs.maintenance.interval\":0}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/settings", admin, "{\"jobs.maintenance.interval\":\"often\"}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/settings", admin, "{\"no.such.setting\":true}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/settings", admin, "{\"jobs.maintenance.interval\":30,\"no.such.setting\":true}").statusCode());
		assertEquals(60, this.setting(admin, "jobs.maintenance.interval").get("value").asLong(), "a rejected change changes nothing");
		
		HttpResponse<String> changed = this.send("PATCH", "/api/settings", admin, "{\"jobs.maintenance.interval\":30}");
		assertEquals(200, changed.statusCode(), changed.body());
		JsonNode interval = this.setting(admin, "jobs.maintenance.interval");
		assertEquals(30, interval.get("value").asLong());
		assertTrue(interval.get("changed").asBoolean());
		assertEquals("admin", interval.get("updatedBy").asString());
		assertEquals(30, this.job(admin, "maintenance").get("intervalMinutes").asLong(), "the job uses the changed interval");
		JsonNode audit = Json.parse(this.send("GET", "/api/audit?action=settings.update", admin, null).body());
		assertEquals("jobs.maintenance.interval: default -> 30", audit.get(0).get("detail").asString());
		
		assertEquals(200, this.send("PATCH", "/api/settings", admin, "{\"jobs.maintenance.interval\":null}").statusCode());
		assertFalse(this.setting(admin, "jobs.maintenance.interval").get("changed").asBoolean(), "null resets a setting to its default");
	}
	
	@Test
	void jobsRunOnDemandAndRecordTheirLastRun() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(403, this.send("GET", "/api/jobs", basic("dev", "developer-pass-1"), null).statusCode());
		JsonNode job = this.job(admin, "maintenance");
		assertTrue(job.get("enabled").asBoolean());
		assertFalse(job.get("nextRunAt").isNull(), "an enabled job is scheduled");
		assertEquals(404, this.send("POST", "/api/jobs/no-such-job/run", admin, null).statusCode());
		assertEquals(403, this.send("POST", "/api/jobs/maintenance/run", basic("dev", "developer-pass-1"), null).statusCode());
		
		assertEquals(200, this.send("PATCH", "/api/settings", admin, "{\"jobs.maintenance.enabled\":false}").statusCode());
		assertTrue(this.job(admin, "maintenance").get("nextRunAt").isNull(), "a disabled job is not scheduled");
		HttpResponse<String> started = this.send("POST", "/api/jobs/maintenance/run", admin, null);
		assertEquals(202, started.statusCode(), started.body());
		JsonNode run = null;
		for (int attempt = 0; attempt < 100 && run == null; attempt++) {
			JsonNode current = this.job(admin, "maintenance");
			if (current.get("runningSince").isNull() && !current.get("lastRun").isNull() && "admin".equals(current.get("lastRun").get("trigger").asString())) {
				run = current.get("lastRun");
			} else {
				Thread.sleep(100);
			}
		}
		assertNotNull(run, "the job did not finish");
		assertTrue(run.get("success").asBoolean(), run.toString());
		assertTrue(run.get("summary").asString().startsWith("Removed "), run.toString());
		assertEquals(200, this.send("PATCH", "/api/settings", admin, "{\"jobs.maintenance.enabled\":true}").statusCode());
		assertFalse(this.job(admin, "maintenance").get("nextRunAt").isNull());
	}
	
	@Test
	void storageQuotaRejectsUploadsBeyondIt() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"quota\",\"type\":\"generic\"}").statusCode());
		assertEquals(403, this.send("GET", "/api/repositories/generic/quota/settings", basic("dev", "developer-pass-1"), null).statusCode());
		assertEquals(400, this.send("PATCH", "/api/repositories/generic/quota/settings", admin, "{\"storage.max-size\":0}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/repositories/generic/quota/settings", admin, "{\"jobs.maintenance.enabled\":false}").statusCode(), "maintenance is no job per repository");
		HttpResponse<String> limited = this.send("PATCH", "/api/repositories/generic/quota/settings", admin, "{\"storage.max-size\":10}");
		assertEquals(200, limited.statusCode(), limited.body());
		assertEquals(10, Json.parse(this.send("GET", "/api/repositories/generic/quota", admin, null).body()).get("maxSize").asLong());
		
		assertEquals(201, this.send("PUT", "/generic/quota/a.txt", admin, "123456").statusCode());
		HttpResponse<String> rejected = this.send("PUT", "/generic/quota/b.txt", admin, "123456");
		assertEquals(507, rejected.statusCode(), rejected.body());
		assertEquals(404, this.send("GET", "/generic/quota/b.txt", admin, null).statusCode(), "a rejected upload stores nothing");
		assertEquals(201, this.send("PUT", "/generic/quota/c.txt", admin, "1234").statusCode(), "an upload that fits exactly is accepted");
		JsonNode audit = Json.parse(this.send("GET", "/api/audit?action=repository.settings.update&repository=quota", admin, null).body());
		assertEquals("storage.max-size: default -> 10", audit.get(0).get("detail").asString());
		
		assertEquals(200, this.send("PATCH", "/api/repositories/generic/quota/settings", admin, "{\"storage.max-size\":null}").statusCode());
		assertTrue(Json.parse(this.send("GET", "/api/repositories/generic/quota", admin, null).body()).get("maxSize").isNull());
		assertEquals(201, this.send("PUT", "/generic/quota/b.txt", admin, "123456").statusCode(), "without a quota the upload is accepted");
	}
	
	@Test
	void remoteRepositoryServesWithoutCachingBeyondTheQuota() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"quota-upstream\",\"type\":\"generic\",\"publicRead\":true}").statusCode());
		assertEquals(201, this.send("PUT", "/generic/quota-upstream/big.txt", admin, "0123456789").statusCode());
		assertEquals(201, this.send("PUT", "/generic/quota-upstream/small.txt", admin, "01").statusCode());
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"quota-remote\",\"type\":\"generic\",\"remote\":{\"url\":\"" + this.base + "/generic/quota-upstream\",\"cacheEnabled\":true}}").statusCode());
		assertEquals(200, this.send("PATCH", "/api/repositories/generic/quota-remote/settings", admin, "{\"storage.max-size\":5}").statusCode());
		
		assertEquals("01", this.send("GET", "/generic/quota-remote/small.txt", admin, null).body());
		assertEquals("0123456789", this.send("GET", "/generic/quota-remote/big.txt", admin, null).body(), "a file beyond the quota is served from the upstream");
		JsonNode cached = Json.parse(this.send("GET", "/api/repositories/generic/quota-remote/tree", admin, null).body()).get("files");
		assertEquals(1, cached.size(), cached.toString());
		assertEquals("small.txt", cached.get(0).get("path").asString(), "only the file that fits is cached");
	}
	
	@Test
	void downloadsAreCountedPerFileVersionAndPackage() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(201, this.send("POST", "/api/repositories", admin, "{\"name\":\"counted\",\"type\":\"generic\"}").statusCode());
		assertEquals(201, this.send("PUT", "/generic/counted/popular.txt", admin, "popular").statusCode());
		assertEquals(201, this.send("PUT", "/generic/counted/rare.txt", admin, "rare").statusCode());
		assertEquals(200, this.send("GET", "/generic/counted/popular.txt", admin, null).statusCode());
		assertEquals(200, this.send("GET", "/generic/counted/popular.txt", admin, null).statusCode());
		assertEquals(200, this.send("HEAD", "/generic/counted/popular.txt", admin, null).statusCode());
		assertEquals(206, this.sendHeaders("GET", "/generic/counted/popular.txt", Map.of("Authorization", admin, "Range", "bytes=2-")).statusCode());
		assertEquals(201, this.send("PUT", "/npm/npm/counted-package", admin, npmPublishBody("counted-package", "1.0.0")).statusCode());
		assertEquals(200, this.send("GET", "/npm/npm/counted-package/-/counted-package-1.0.0.tgz", admin, null).statusCode());
		this.server.services().downloads().flush();
		
		JsonNode files = Json.parse(this.send("GET", "/api/repositories/generic/counted/tree", admin, null).body()).get("files");
		Map<String, JsonNode> byPath = new HashMap<>();
		files.forEach(file -> byPath.put(file.get("path").asString(), file));
		assertEquals(2, byPath.get("popular.txt").get("downloads").asLong(), "HEAD and a range in the middle of the file are no downloads");
		assertFalse(byPath.get("popular.txt").get("lastDownloadedAt").isNull());
		assertEquals(0, byPath.get("rare.txt").get("downloads").asLong());
		assertTrue(byPath.get("rare.txt").get("lastDownloadedAt").isNull());
		JsonNode sorted = Json.parse(this.send("GET", "/api/files?repository=counted&sort=downloads", admin, null).body());
		assertEquals("popular.txt", sorted.get(0).get("path").asString());
		assertEquals("rare.txt", Json.parse(this.send("GET", "/api/files?repository=counted&sort=downloads&dir=asc", admin, null).body()).get(0).get("path").asString());
		
		JsonNode pkg = Json.parse(this.send("GET", "/api/repositories/npm/npm/packages/counted-package", admin, null).body());
		assertEquals(1, pkg.get("downloads").asLong());
		assertEquals(1, pkg.get("versions").get(0).get("downloads").asLong());
		assertEquals(1, pkg.get("files").get(0).get("downloads").asLong());
		JsonNode packages = Json.parse(this.send("GET", "/api/packages?type=npm&q=counted-package&sort=downloads", admin, null).body());
		assertEquals(1, packages.get(0).get("downloads").asLong());
		JsonNode listed = Json.parse(this.send("GET", "/api/repositories/npm/npm/packages?q=counted-package", admin, null).body());
		assertEquals(1, listed.get(0).get("downloads").asLong());
		
		assertEquals(200, this.send("PATCH", "/api/settings", admin, "{\"downloads.statistics\":false}").statusCode());
		assertEquals(200, this.send("GET", "/generic/counted/rare.txt", admin, null).statusCode());
		this.server.services().downloads().flush();
		assertEquals(200, this.send("PATCH", "/api/settings", admin, "{\"downloads.statistics\":null}").statusCode());
		JsonNode rare = Json.parse(this.send("GET", "/api/files?repository=counted&q=rare", admin, null).body()).get(0);
		assertEquals(0, rare.get("downloads").asLong(), "disabled statistics count nothing");
	}
	
	private JsonNode setting(String authorization, String key) throws Exception {
		for (JsonNode setting : Json.parse(this.send("GET", "/api/settings", authorization, null).body())) {
			if (key.equals(setting.get("key").asString())) {
				return setting;
			}
		}
		throw new AssertionError("No setting " + key);
	}
	
	private JsonNode job(String authorization, String name) throws Exception {
		for (JsonNode job : Json.parse(this.send("GET", "/api/jobs", authorization, null).body())) {
			if (name.equals(job.get("name").asString())) {
				return job;
			}
		}
		throw new AssertionError("No job " + name);
	}
	
	private HttpResponse<String> sendHeaders(String method, String path, Map<String, String> headers) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.noBody());
		headers.forEach(builder::header);
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}
	
	@Test
	void storageLocationsAndTemporaryFiles() throws Exception {
		String admin = basic("admin", ADMIN_PASSWORD);
		assertEquals(403, this.send("GET", "/api/storage/locations", basic("dev", "developer-pass-1"), null).statusCode());
		HttpResponse<String> listed = this.send("GET", "/api/storage/locations", admin, null);
		assertEquals(200, listed.statusCode(), listed.body());
		JsonNode locations = Json.parse(listed.body());
		JsonNode defaultLocation = null;
		for (JsonNode location : locations) {
			if ("default".equals(location.get("id").asString())) {
				defaultLocation = location;
			}
		}
		assertNotNull(defaultLocation, listed.body());
		assertTrue(defaultLocation.get("config").get("followsStoragePath").asBoolean());
		assertEquals(storage.toString(), defaultLocation.get("config").get("effectivePath").asString());
		
		// Validation errors of the builders are answered with 400
		assertEquals(400, this.send("POST", "/api/storage/locations", admin, "{\"name\":\"bad\",\"type\":\"local\",\"path\":\"relative\"}").statusCode());
		assertEquals(400, this.send("POST", "/api/storage/locations", admin, "{\"name\":\"remote\",\"type\":\"sftp\",\"host\":\"example.com\",\"username\":\"u1\",\"password\":\"pw\"}").statusCode(),
			"the host key fingerprint is mandatory");
		assertEquals(400, this.send("POST", "/api/storage/locations", admin, "{\"name\":\"same\",\"type\":\"local\",\"path\":\"" + storage + "\"}").statusCode(),
			"two locations must not store to the same place");
		HttpResponse<String> remote = this.send("POST", "/api/storage/locations", admin, "{\"name\":\"remote\",\"type\":\"sftp\",\"host\":\"127.0.0.1\",\"port\":1,\"username\":\"u1\","
			+ "\"password\":\"secret-password\",\"hostKeyFingerprint\":\"SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8\"}");
		assertEquals(201, remote.statusCode(), remote.body());
		assertFalse(remote.body().contains("secret-password"), "secrets are never returned");
		assertTrue(Json.parse(remote.body()).get("config").get("passwordConfigured").asBoolean());
		String remoteId = Json.parse(remote.body()).get("id").asString();
		HttpResponse<String> failedTest = this.send("POST", "/api/storage/locations/" + remoteId + "/test", admin, null);
		assertEquals(200, failedTest.statusCode(), failedTest.body());
		assertFalse(Json.parse(failedTest.body()).get("success").asBoolean(), "an unreachable location fails its test without failing the request");
		assertEquals(204, this.send("DELETE", "/api/storage/locations/" + remoteId, admin, null).statusCode());
		
		Path other = java.nio.file.Files.createDirectories(storage.resolve("other-location"));
		HttpResponse<String> created = this.send("POST", "/api/storage/locations", admin, "{\"name\":\"other\",\"type\":\"local\",\"path\":\"" + other + "\"}");
		assertEquals(201, created.statusCode(), created.body());
		String id = Json.parse(created.body()).get("id").asString();
		HttpResponse<String> tested = this.send("POST", "/api/storage/locations/" + id + "/test", admin, null);
		assertTrue(Json.parse(tested.body()).get("success").asBoolean(), tested.body());
		HttpResponse<String> renamed = this.send("PATCH", "/api/storage/locations/" + id, admin, "{\"name\":\"other-renamed\",\"state\":\"read_only\"}");
		assertEquals(200, renamed.statusCode(), renamed.body());
		assertEquals("read_only", Json.parse(renamed.body()).get("state").asString());
		assertTrue(Json.parse(renamed.body()).get("lastTest").get("success").asBoolean());
		assertEquals(409, this.send("POST", "/api/storage/locations/" + id + "/write-target", admin, null).statusCode(), "a read only location can not be the write target");
		assertEquals(409, this.send("POST", "/api/storage/migrations", admin, "{\"source\":\"default\",\"target\":\"" + id + "\"}").statusCode(), "the target must be active");
		assertEquals(400, this.send("POST", "/api/storage/migrations", admin, "{\"source\":\"default\",\"target\":\"default\"}").statusCode());
		assertEquals(409, this.send("DELETE", "/api/storage/locations/default", admin, null).statusCode(), "the write target can not be deleted");
		
		// A full sweep started by hand runs in the job storage-sweep right away, its progress is shown with the location
		assertEquals(403, this.send("POST", "/api/storage/locations/" + id + "/sweep", basic("dev", "developer-pass-1"), null).statusCode());
		assertEquals(404, this.send("POST", "/api/storage/locations/unknown/sweep", admin, null).statusCode());
		HttpResponse<String> sweep = this.send("POST", "/api/storage/locations/" + id + "/sweep", admin, null);
		assertEquals(202, sweep.statusCode(), sweep.body());
		assertFalse(Json.parse(sweep.body()).get("fullSweep").isNull(), sweep.body());
		JsonNode fullSweep = null;
		for (int attempt = 0; attempt < 100; attempt++) {
			fullSweep = Json.parse(this.send("GET", "/api/storage/locations/" + id, admin, null).body()).get("fullSweep");
			if (!fullSweep.get("finishedAt").isNull() && !fullSweep.get("running").asBoolean()) {
				break;
			}
			Thread.sleep(100);
		}
		assertFalse(fullSweep.get("finishedAt").isNull(), fullSweep.toString());
		assertEquals(256, fullSweep.get("totalPrefixes").asInt());
		assertEquals(0, fullSweep.get("missingBlobs").asLong());
		assertEquals(204, this.send("DELETE", "/api/storage/locations/" + id, admin, null).statusCode());
		assertEquals(404, this.send("GET", "/api/storage/locations/" + id, admin, null).statusCode());
		assertEquals(200, this.send("GET", "/api/storage/migrations", admin, null).statusCode());
		assertEquals(400, this.send("POST", "/api/storage/locations/host-key", admin, "{\"host\":\"bad host\"}").statusCode());
		
		// The temporary directory, files younger than the minimum age are kept
		Path temp = storage.resolve("tmp");
		Path old = java.nio.file.Files.writeString(temp.resolve("old-upload.tmp"), "old");
		java.nio.file.Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofHours(2))));
		HttpResponse<String> stats = this.send("GET", "/api/storage/temp", admin, null);
		assertEquals(200, stats.statusCode(), stats.body());
		assertEquals(temp.toString(), Json.parse(stats.body()).get("path").asString());
		assertEquals(60, Json.parse(stats.body()).get("clearMinAgeMinutes").asLong());
		assertEquals(400, this.send("POST", "/api/storage/temp/clear?minAgeMinutes=5", admin, null).statusCode(), "below the minimum age of the setting");
		HttpResponse<String> cleared = this.send("POST", "/api/storage/temp/clear", admin, null);
		assertEquals(200, cleared.statusCode(), cleared.body());
		assertTrue(Json.parse(cleared.body()).get("deletedFiles").asInt() >= 1);
		assertFalse(java.nio.file.Files.exists(old));
	}
	
	private HttpResponse<String> sendBytes(String method, URI uri, String authorization, String contentType, byte[] body) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(uri).method(method, HttpRequest.BodyPublishers.ofByteArray(body)).header("Authorization", authorization);
		if (contentType != null) {
			builder.header("Content-Type", contentType);
		}
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}
	
	private String createToken(String authorization) throws Exception {
		HttpResponse<String> response = this.send("POST", "/api/tokens", authorization, "{\"name\":\"ci\",\"level\":\"WRITE\",\"expiresInDays\":1}");
		assertEquals(201, response.statusCode(), response.body());
		return Json.parse(response.body()).get("token").asString();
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
	
	private HttpResponse<String> sendWith(String method, String path, String authorization, String body, Map<String, String> headers) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path))
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (authorization != null) {
			builder.header("Authorization", authorization);
		}
		if (body != null) {
			builder.header("Content-Type", "application/json");
		}
		headers.forEach(builder::header);
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}
	
	private record Mail(String to, String subject, String text) {}
}
