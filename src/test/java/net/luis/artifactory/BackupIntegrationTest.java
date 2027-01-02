package net.luis.artifactory;

import net.luis.artifactory.config.*;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.repository.OpenPgpVerifier;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.TarWriter;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.*;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks backups, exports and imports against two servers with their own databases in one PostgreSQL container, skipped if docker is not available.<br>
 * <p>
 *     The source server holds repositories of several types and classes, users, a group with a grant, a token and a changed setting.
 *     Its full backup is restored into the second, empty server, and its repositories are imported into the source server itself to check the conflicts.
 * </p>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BackupIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";
	private static final String TARGET_PASSWORD = "target-password-123";
	private static final String ALICE_PASSWORD = "alice-password-123";
	private static final String PASSPHRASE = "a long backup passphrase";
	private static final String SERVER_PASSPHRASE = "the passphrase of the server";
	private static final String JAR = "/maven/releases/net/example/lib/1.0/lib-1.0.jar";
	private static final String CONTENT = "the shared content";

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path sourceStorage;
	@TempDir
	static Path targetStorage;

	private final HttpClient client = HttpClient.newHttpClient();
	private Application.Server source;
	private Application.Server target;
	private String admin;
	private String targetAdmin;
	private String token;
	private byte[] debianKey;

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private static int freePort() throws IOException {
		try (ServerSocket socket = new ServerSocket(0)) {
			return socket.getLocalPort();
		}
	}

	private static Application.Server start(Path storage, String database, String password, String backupPassphrase) throws Exception {
		Map<String, String> env = new HashMap<>(Map.of(
			EnvKeys.PORT, String.valueOf(freePort()),
			EnvKeys.STORAGE_PATH, storage.toString(),
			EnvKeys.ADMIN_PASSWORD, password,
			EnvKeys.DEBIAN_ARCHITECTURES, "amd64"
		));
		if (backupPassphrase != null) {
			env.put(EnvKeys.BACKUP_PASSPHRASE, backupPassphrase);
		}
		ServerConfig config = ServerConfig.from(Env.of(env));
		String url = POSTGRES.getJdbcUrl().replace("/" + POSTGRES.getDatabaseName(), "/" + database);
		return Application.start(config, new DatabaseConfig(url, POSTGRES.getUsername(), POSTGRES.getPassword(), 4), MailSender.disabled());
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

	private static byte[] deb(String name, String version) throws IOException {
		String control = "Package: " + name + "\nVersion: " + version + "\nArchitecture: amd64\nMaintainer: Tests <tests@example.com>\nDescription: backed up\n";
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
		deb.writeBytes(arMember("data.tar.gz", "data".getBytes(StandardCharsets.UTF_8)));
		return deb.toByteArray();
	}

	@BeforeAll
	void start() throws Exception {
		try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()); Statement statement = connection.createStatement()) {
			statement.execute("CREATE DATABASE restored");
		}
		this.source = start(sourceStorage, POSTGRES.getDatabaseName(), ADMIN_PASSWORD, SERVER_PASSPHRASE);
		this.target = start(targetStorage, "restored", TARGET_PASSWORD, null);
		this.admin = basic("admin", ADMIN_PASSWORD);
		this.targetAdmin = basic("admin", TARGET_PASSWORD);

		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"releases\",\"type\":\"maven\"}");
		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"files\",\"type\":\"generic\"}");
		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"files-copy\",\"type\":\"generic\"}");
		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"deb\",\"type\":\"debian\"}");
		this.expect(201, this.source, "POST", "/api/repositories", this.admin,
			"{\"name\":\"proxy\",\"type\":\"maven\",\"remote\":{\"url\":\"https://repo.example.com/maven2\",\"cacheEnabled\":true,\"username\":\"up\",\"password\":\"upstream-secret\"}}");
		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"all\",\"type\":\"maven\",\"members\":[\"releases\",\"proxy\"]}");
		this.expect(201, this.source, "PUT", JAR, this.admin, "the jar");
		this.expect(201, this.source, "PUT", "/generic/files/docs/a.txt", this.admin, CONTENT);
		this.expect(201, this.source, "PUT", "/generic/files-copy/a.txt", this.admin, CONTENT);
		this.expect(201, this.sendBytes(this.source, "PUT", "/debian/deb/pool/stable/main/upload.deb", this.admin, deb("lat-backup", "1.0-1")));
		this.debianKey = this.expect(200, this.source, "GET", "/debian/deb/public.key", this.admin, null).body().getBytes(StandardCharsets.UTF_8);

		this.expect(201, this.source, "POST", "/api/users", this.admin, "{\"username\":\"alice\",\"password\":\"" + ALICE_PASSWORD + "\"}");
		this.expect(201, this.source, "POST", "/api/groups", this.admin, "{\"name\":\"team\",\"members\":[\"alice\"]}");
		this.expect(200, this.source, "PUT", "/api/permissions", this.admin, "{\"repository\":\"releases\",\"group\":\"team\",\"level\":\"WRITE\"}");
		this.token = Json.parse(this.expect(201, this.source, "POST", "/api/tokens", basic("alice", ALICE_PASSWORD), "{\"name\":\"ci\",\"level\":\"READ\"}").body()).get("token").asString();
		this.expect(200, this.source, "PATCH", "/api/settings", this.admin, "{\"vulnerabilities.rescan-hours\": 48}");
	}

	@AfterAll
	void stop() {
		for (Application.Server server : new Application.Server[] { this.source, this.target }) {
			if (server != null) {
				server.stop();
			}
		}
	}

	//region Helpers
	private String base(Application.Server server) {
		return "http://localhost:" + server.port();
	}

	private HttpResponse<String> expect(int status, HttpResponse<String> response) {
		assertEquals(status, response.statusCode(), response.request().method() + " " + response.request().uri() + ": " + response.body());
		return response;
	}

	private HttpResponse<String> expect(int status, Application.Server server, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		return this.expect(status, this.send(server, method, path, authorization, body));
	}

	private HttpResponse<String> send(Application.Server server, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base(server) + path))
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
		if (authorization != null) {
			builder.header("Authorization", authorization);
		}
		if (body != null && path.startsWith("/api/")) {
			builder.header("Content-Type", "application/json");
		}
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> sendBytes(Application.Server server, String method, String path, String authorization, byte[] body) throws IOException, InterruptedException {
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base(server) + path)).method(method, HttpRequest.BodyPublishers.ofByteArray(body))
			.header("Authorization", authorization).header("Content-Type", "application/octet-stream").build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private byte[] download(Application.Server server, String path, String authorization) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base(server) + path)).GET();
		if (authorization != null) {
			builder.header("Authorization", authorization);
		}
		HttpResponse<byte[]> response = this.client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
		assertEquals(200, response.statusCode(), path);
		return response.body();
	}

	/**
	 * Waits until the export or, with {@code imported}, the import of an archive ended.<br>
	 */
	private JsonNode await(Application.Server server, String authorization, String id, boolean imported) throws Exception {
		for (int attempt = 0; attempt < 600; attempt++) {
			HttpResponse<String> response = this.send(server, "GET", "/api/backups/" + id, authorization, null);
			if (response.statusCode() == 401) {
				// A full restore replaces the administrator of the target with the one of the backup
				response = this.send(server, "GET", "/api/backups/" + id, this.admin, null);
			}
			JsonNode archive = Json.parse(this.expect(200, response).body());
			String status = imported ? archive.get("lastImport").get("status").asString() : archive.get("status").asString();
			if (!"queued".equals(status) && !"running".equals(status)) {
				return archive;
			}
			Thread.sleep(100);
		}
		throw new AssertionError("The backup " + id + " did not finish");
	}

	private JsonNode export(String body) throws Exception {
		JsonNode queued = Json.parse(this.expect(202, this.source, "POST", "/api/backups", this.admin, body).body());
		JsonNode archive = this.await(this.source, this.admin, queued.get("id").asString(), false);
		assertEquals("completed", archive.get("status").asString(), archive.toString());
		return archive;
	}

	private JsonNode importArchive(Application.Server server, String authorization, String id, String body) throws Exception {
		this.expect(202, server, "POST", "/api/backups/" + id + "/import", authorization, body);
		return this.await(server, authorization, id, true).get("lastImport");
	}

	private static Map<String, String> actions(JsonNode report) {
		Map<String, String> actions = new HashMap<>();
		report.get("repositories").forEach(repository -> actions.put(repository.get("name").asString(), repository.get("action").asString()
			+ (repository.get("target").isNull() ? "" : ":" + repository.get("target").asString())));
		return actions;
	}
	//endregion

	@Test
	void fullBackupRestoresAnEmptyInstance() throws Exception {
		// A full backup carries every secret of the instance, without a passphrase it has to be confirmed
		HttpResponse<String> unconfirmed = this.expect(400, this.source, "POST", "/api/backups", this.admin, "{\"kind\":\"full\"}");
		assertTrue(unconfirmed.body().contains("passphrase"), unconfirmed.body());
		JsonNode archive = this.export("{\"kind\":\"full\",\"passphrase\":\"" + PASSPHRASE + "\"}");
		String id = archive.get("id").asString();
		assertTrue(archive.get("encrypted").asBoolean());
		Path file = sourceStorage.resolve("backups").resolve(id + ".archive");
		if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
			assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file), "an archive is only readable by the server");
		}
		JsonNode manifest = archive.get("manifest");
		assertEquals(1, manifest.get("format").asInt());
		assertTrue(manifest.get("secrets").toString().contains("pepper"), manifest.toString());
		assertTrue(manifest.get("secrets").toString().contains("debian-signing-key.asc"), manifest.toString());
		assertTrue(manifest.get("tables").get("users").asLong() >= 2);
		assertFalse(manifest.get("tables").has("sessions"), "sessions are left out");
		// The two generic files share their content, the archive holds it once
		assertTrue(manifest.get("blobs").asLong() < manifest.get("tables").get("files").asLong(), manifest.toString());

		// The web ui downloads with a ticket, which is only accepted for the download it names
		String path = "/api/backups/" + id + "/download";
		String url = Json.parse(this.expect(201, this.source, "POST", "/api/downloads", this.admin, "{\"path\":\"" + path + "\"}").body()).get("url").asString();
		byte[] bytes = this.download(this.source, url, null);
		assertArrayEquals(bytes, this.download(this.source, path, this.admin));
		assertEquals(403, this.send(this.source, "GET", path, basic("alice", ALICE_PASSWORD), null).statusCode());
		assertEquals(400, this.send(this.source, "POST", "/api/downloads", basic("alice", ALICE_PASSWORD), "{\"path\":\"" + path + "\"}").statusCode());

		JsonNode uploaded = Json.parse(this.expect(201, this.sendBytes(this.target, "POST", "/api/backups/upload", this.targetAdmin, bytes)).body());
		String uploadedId = uploaded.get("id").asString();
		assertTrue(uploaded.get("encrypted").asBoolean());
		assertTrue(uploaded.get("manifest").isNull(), "an encrypted upload is only read with its passphrase");
		assertEquals(400, this.send(this.target, "POST", "/api/backups/" + uploadedId + "/import", this.targetAdmin, "{\"mode\":\"full\"}").statusCode());
		assertEquals(400, this.send(this.target, "POST", "/api/backups/" + uploadedId + "/inspect", this.targetAdmin, "{\"passphrase\":\"a wrong passphrase\"}").statusCode());
		JsonNode inspected = Json.parse(this.expect(200, this.target, "POST", "/api/backups/" + uploadedId + "/inspect", this.targetAdmin, "{\"passphrase\":\"" + PASSPHRASE + "\"}").body());
		assertEquals("full", inspected.get("kind").asString());

		JsonNode report = this.importArchive(this.target, this.targetAdmin, uploadedId, "{\"mode\":\"full\",\"passphrase\":\"" + PASSPHRASE + "\"}");
		assertEquals("completed", report.get("status").asString(), report.toString());
		assertEquals("created", actions(report).get("maven/releases").split(":")[0]);

		// The users, the pepper and the token came with the backup, the administrator of the target is the one of the backup now
		this.expect(200, this.target, "GET", "/api/me", basic("alice", ALICE_PASSWORD), null);
		this.expect(200, this.target, "GET", "/api/me", this.admin, null);
		assertEquals(401, this.send(this.target, "GET", "/api/me", this.targetAdmin, null).statusCode());
		assertEquals("the jar", this.expect(200, this.target, "GET", JAR, "Bearer " + this.token, null).body());

		// The content and everything generated from it
		assertEquals(CONTENT, this.expect(200, this.target, "GET", "/generic/files/docs/a.txt", this.admin, null).body());
		assertEquals(CONTENT, this.expect(200, this.target, "GET", "/generic/files-copy/a.txt", this.admin, null).body());
		assertTrue(this.expect(200, this.target, "GET", "/maven/releases/net/example/lib/maven-metadata.xml", this.admin, null).body().contains("<version>1.0</version>"));
		assertEquals("the jar", this.expect(200, this.target, "GET", "/maven/all/net/example/lib/1.0/lib-1.0.jar", this.admin, null).body());
		assertArrayEquals(this.debianKey, this.expect(200, this.target, "GET", "/debian/deb/public.key", this.admin, null).body().getBytes(StandardCharsets.UTF_8), "the signing key was restored");
		String release = OpenPgpVerifier.verifyClearSigned(this.expect(200, this.target, "GET", "/debian/deb/dists/stable/InRelease", this.admin, null).body(),
			OpenPgpVerifier.publicKeys(new String(this.debianKey, StandardCharsets.UTF_8)));
		assertTrue(release.contains("main/binary-amd64/Packages"), release);
		assertTrue(this.expect(200, this.target, "GET", "/debian/deb/dists/stable/main/binary-amd64/Packages", this.admin, null).body().contains("Package: lat-backup"));

		// The configuration
		JsonNode proxy = Json.parse(this.expect(200, this.target, "GET", "/api/repositories/maven/proxy", this.admin, null).body());
		assertTrue(proxy.get("remote").get("hasPassword").asBoolean());
		assertTrue(this.expect(200, this.target, "GET", "/api/permissions?group=team", this.admin, null).body().contains("releases"));
		assertTrue(this.expect(200, this.target, "GET", "/api/groups/team", this.admin, null).body().contains("alice"));
		JsonNode settings = Json.parse(this.expect(200, this.target, "GET", "/api/settings", this.admin, null).body());
		for (JsonNode setting : settings) {
			if ("vulnerabilities.rescan-hours".equals(setting.get("key").asString())) {
				assertEquals(48, setting.get("value").asInt());
			}
		}
		assertTrue(this.expect(200, this.target, "GET", "/api/audit?action=backup.import", this.admin, null).body().contains(uploadedId), "the restore is audited after it replaced the audit log");
	}

	@Test
	void repositoryImportsSkipRenameAndReplace() throws Exception {
		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"swap\",\"type\":\"generic\"}");
		this.expect(201, this.source, "PUT", "/generic/swap/swap.txt", this.admin, "swap");
		JsonNode archive = this.export("{\"kind\":\"repositories\",\"repositories\":[\"files\",\"releases\",\"swap\"]}");
		String id = archive.get("id").asString();
		assertFalse(archive.get("encrypted").asBoolean());
		assertFalse(archive.get("manifest").get("tables").has("users"), "an export of repositories carries no users");
		assertEquals(3, archive.get("manifest").get("repositories").size());

		JsonNode skipped = this.importArchive(this.source, this.admin, id, "{\"conflict\":\"skip\"}");
		assertEquals("completed", skipped.get("status").asString(), skipped.toString());
		assertEquals(Map.of("generic/files", "skipped", "maven/releases", "skipped", "generic/swap", "skipped"), actions(skipped));

		assertEquals(List.of("group:team"), archive.get("manifest").get("grantSubjects").valueStream().map(JsonNode::asString).toList());
		JsonNode renamed = this.importArchive(this.source, this.admin, id, "{\"conflict\":\"rename\",\"repositories\":[\"files\",\"releases\"],\"grantSubjects\":[\"group:team\"]}");
		assertEquals("completed", renamed.get("status").asString(), renamed.toString());
		String renamedFiles = actions(renamed).get("generic/files");
		assertTrue(renamedFiles.startsWith("renamed:generic/files-imported"), renamedFiles);
		assertTrue(actions(renamed).get("maven/releases").startsWith("renamed:maven/releases-imported"), renamed.toString());
		assertEquals(CONTENT, this.expect(200, this.source, "GET", "/" + renamedFiles.substring("renamed:".length()) + "/docs/a.txt", this.admin, null).body());
		assertTrue(this.expect(200, this.source, "GET", "/api/permissions?group=team", this.admin, null).body().contains("releases-imported"), "the grants are imported with the new name");
		// A grant names a user or group by name only, it is only imported for the subjects the administrator confirms
		JsonNode unconfirmed = this.importArchive(this.source, this.admin, id, "{\"conflict\":\"rename\",\"repositories\":[\"releases\"]}");
		String unconfirmedTarget = actions(unconfirmed).get("maven/releases").substring("renamed:".length());
		assertFalse(this.expect(200, this.source, "GET", "/api/permissions?group=team", this.admin, null).body().contains("\"" + unconfirmedTarget + "\""), unconfirmed.toString());
		assertTrue(unconfirmed.get("warnings").toString().contains("group:team"), unconfirmed.toString());

		// Replace deletes what was added after the export
		this.expect(201, this.source, "PUT", "/generic/files/later.txt", this.admin, "later");
		// but keeps what refers to the repository from outside the archive: the membership in a virtual repository, the scoped webhooks and the grants
		String webhook = Json.parse(this.expect(201, this.source, "POST", "/api/webhooks", this.admin,
			"{\"repository\":\"releases\",\"url\":\"https://hooks.example.com/releases\",\"events\":[\"artifact.published\"],\"active\":false}").body()).get("id").asString();
		// A repository of another type is not in the way, both keep the name
		this.expect(204, this.source, "DELETE", "/api/repositories/generic/swap", this.admin, null);
		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"swap\",\"type\":\"npm\"}");
		JsonNode replaced = this.importArchive(this.source, this.admin, id, "{\"conflict\":\"replace\",\"repositories\":[\"files\",\"swap\",\"releases\"]}");
		assertEquals("completed", replaced.get("status").asString(), replaced.toString());
		assertEquals("replaced:generic/files", actions(replaced).get("generic/files"));
		assertEquals("replaced:maven/releases", actions(replaced).get("maven/releases"));
		assertTrue(Json.parse(this.expect(200, this.source, "GET", "/api/repositories/maven/all", this.admin, null).body()).get("members").toString().contains("\"releases\""), "the virtual repository keeps the replaced member");
		assertEquals("maven/releases", Json.parse(this.expect(200, this.source, "GET", "/api/webhooks/" + webhook, this.admin, null).body()).get("repository").asString());
		assertTrue(this.expect(200, this.source, "GET", "/api/permissions?group=team", this.admin, null).body().contains("\"maven/releases\""), "the grants of the replaced repository are kept");
		assertEquals("the jar", this.expect(200, this.source, "GET", "/maven/all/net/example/lib/1.0/lib-1.0.jar", this.admin, null).body());
		this.expect(204, this.source, "DELETE", "/api/webhooks/" + webhook, this.admin, null);
		assertEquals("created:generic/swap", actions(replaced).get("generic/swap"));
		assertEquals("swap", this.expect(200, this.source, "GET", "/generic/swap/swap.txt", this.admin, null).body());
		assertEquals(404, this.send(this.source, "GET", "/generic/files/later.txt", this.admin, null).statusCode());
		assertEquals(CONTENT, this.expect(200, this.source, "GET", "/generic/files/docs/a.txt", this.admin, null).body());
		assertEquals("npm", Json.parse(this.expect(200, this.source, "GET", "/api/repositories/npm/swap", this.admin, null).body()).get("type").asString());

		// A full restore needs a full backup, and an instance that is not empty needs the confirmation
		assertEquals(400, this.send(this.source, "POST", "/api/backups/" + id + "/import", this.admin, "{\"mode\":\"full\"}").statusCode());
		JsonNode full = this.export("{\"kind\":\"full\",\"includeAudit\":false,\"confirmUnencrypted\":true}");
		assertTrue(full.get("warnings").toString().contains("not encrypted"), full.toString());
		JsonNode refused = this.importArchive(this.source, this.admin, full.get("id").asString(), "{\"mode\":\"full\"}");
		assertEquals("failed", refused.get("status").asString());
		assertTrue(refused.get("error").asString().contains("not empty"), refused.toString());
		assertTrue(this.expect(200, this.source, "GET", "/api/audit?action=backup.import", this.admin, null).body().contains("failed"));

		this.expect(204, this.source, "DELETE", "/api/backups/" + id, this.admin, null);
		assertEquals(404, this.send(this.source, "GET", "/api/backups/" + id, this.admin, null).statusCode());
	}

	@Test
	void archivesAreEncryptedAndOpenedWithThePassphraseOfTheServer() throws Exception {
		this.expect(400, this.source, "POST", "/api/backups", this.admin, "{\"kind\":\"repositories\",\"repositories\":[\"files\"],\"passphrase\":\"" + PASSPHRASE + "\",\"useServerPassphrase\":true}");
		// The target has no passphrase of its own, its administrator is replaced by the one of the source once the full backup was restored
		HttpResponse<String> withoutPassphrase = this.send(this.target, "POST", "/api/backups", this.targetAdmin, "{\"kind\":\"full\",\"useServerPassphrase\":true}");
		if (withoutPassphrase.statusCode() == 401) {
			withoutPassphrase = this.send(this.target, "POST", "/api/backups", this.admin, "{\"kind\":\"full\",\"useServerPassphrase\":true}");
		}
		this.expect(400, withoutPassphrase);
		assertTrue(withoutPassphrase.body().contains("ARTIFACTORY_BACKUP_PASSPHRASE"), withoutPassphrase.body());
		JsonNode archive = this.export("{\"kind\":\"repositories\",\"repositories\":[\"files\"],\"useServerPassphrase\":true}");
		String id = archive.get("id").asString();
		assertTrue(archive.get("encrypted").asBoolean(), archive.toString());
		this.expect(400, this.source, "POST", "/api/backups/" + id + "/inspect", this.admin, "{\"passphrase\":\"" + PASSPHRASE + "\"}");
		this.expect(200, this.source, "POST", "/api/backups/" + id + "/inspect", this.admin, "{\"passphrase\":\"" + SERVER_PASSPHRASE + "\"}");
		this.expect(200, this.source, "POST", "/api/backups/" + id + "/inspect", this.admin, "{\"useServerPassphrase\":true}");
		// A verification reads the whole archive without importing it
		this.expect(400, this.source, "POST", "/api/backups/" + id + "/verify", this.admin, null);
		this.expect(202, this.source, "POST", "/api/backups/" + id + "/verify", this.admin, "{\"useServerPassphrase\":true}");
		JsonNode verified = null;
		for (int attempt = 0; attempt < 300; attempt++) {
			verified = Json.parse(this.expect(200, this.source, "GET", "/api/backups/" + id, this.admin, null).body()).get("lastVerify");
			if (!"queued".equals(verified.get("status").asString()) && !"running".equals(verified.get("status").asString())) {
				break;
			}
			Thread.sleep(100);
		}
		assertEquals("completed", Objects.requireNonNull(verified).get("status").asString(), verified.toString());
		assertTrue(verified.get("rows").asLong() > 0, verified.toString());
		JsonNode report = this.importArchive(this.source, this.admin, id, "{\"conflict\":\"rename\",\"useServerPassphrase\":true}");
		assertEquals("completed", report.get("status").asString(), report.toString());
		for (String target : actions(report).values()) {
			this.expect(204, this.source, "DELETE", "/api/repositories/" + target.substring(target.indexOf(':') + 1), this.admin, null);
		}
		this.expect(204, this.source, "DELETE", "/api/backups/" + id, this.admin, null);
	}

	@Test
	void unencryptedRepositoryExportsLeaveOutUpstreamPasswords() throws Exception {
		JsonNode plain = this.export("{\"kind\":\"repositories\",\"repositories\":[\"proxy\"]}");
		assertTrue(plain.get("warnings").toString().contains("upstream password of the remote repository maven/proxy"), plain.toString());
		byte[] bytes = this.download(this.source, "/api/backups/" + plain.get("id").asString() + "/download", this.admin);
		assertFalse(new String(bytes, StandardCharsets.ISO_8859_1).contains("upstream-secret"), "the password is not in the archive");
		JsonNode encrypted = this.export("{\"kind\":\"repositories\",\"repositories\":[\"proxy\"],\"passphrase\":\"" + PASSPHRASE + "\"}");
		assertFalse(encrypted.get("warnings").toString().contains("upstream password"), encrypted.toString());
		this.expect(204, this.source, "DELETE", "/api/backups/" + plain.get("id").asString(), this.admin, null);
		this.expect(204, this.source, "DELETE", "/api/backups/" + encrypted.get("id").asString(), this.admin, null);
	}

	@Test
	void archivesOfNewerServersAndDamagedArchivesAreRefused() throws Exception {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (TarWriter tar = new TarWriter(output)) {
			tar.file("manifest.json", ("{\"format\":99,\"serverVersion\":\"9.0.0\",\"schemaVersion\":\"9.0.0\",\"createdAt\":\"2026-01-01T00:00:00Z\",\"kind\":\"full\"}").getBytes(StandardCharsets.UTF_8), 0);
		}
		HttpResponse<String> newer = this.sendBytes(this.source, "POST", "/api/backups/upload", this.admin, output.toByteArray());
		assertEquals(400, newer.statusCode());
		assertTrue(newer.body().contains("newer server"), newer.body());
		assertEquals(400, this.sendBytes(this.source, "POST", "/api/backups/upload", this.admin, "no archive".getBytes(StandardCharsets.UTF_8)).statusCode());

		JsonNode archive = this.export("{\"kind\":\"repositories\",\"repositories\":[\"files\"]}");
		byte[] bytes = this.download(this.source, "/api/backups/" + archive.get("id").asString() + "/download", this.admin);
		byte[] truncated = Arrays.copyOf(bytes, bytes.length / 2);
		String id = Json.parse(this.expect(201, this.sendBytes(this.source, "POST", "/api/backups/upload", this.admin, truncated)).body()).get("id").asString();
		int repositories = Json.parse(this.expect(200, this.source, "GET", "/api/repositories", this.admin, null).body()).size();
		JsonNode report = this.importArchive(this.source, this.admin, id, "{\"conflict\":\"rename\"}");
		assertEquals("failed", report.get("status").asString(), report.toString());
		assertEquals(repositories, Json.parse(this.expect(200, this.source, "GET", "/api/repositories", this.admin, null).body()).size(), "a failed import changes nothing");
	}

	@Test
	void importsRestoreDamagedBlobsAndExportsWarnAboutThem() throws Exception {
		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"heal\",\"type\":\"generic\"}");
		String content = "content that the disk damages later";
		this.expect(201, this.source, "PUT", "/generic/heal/heal.txt", this.admin, content);
		String sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8)));
		JsonNode archive = this.export("{\"kind\":\"repositories\",\"repositories\":[\"heal\"]}");
		assertFalse(archive.get("warnings").toString().contains("integrity check"), archive.toString());

		// The disk damages the blob and the integrity check reports it
		Path blob = sourceStorage.resolve("blobs").resolve(sha256.substring(0, 2)).resolve(sha256.substring(2, 4)).resolve(sha256);
		byte[] damaged = content.toUpperCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8);
		Files.write(blob, damaged);
		String damagedSha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(damaged));
		try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
			 PreparedStatement statement = connection.prepareStatement("INSERT INTO integrity_problems (repository, path, sha256, kind, expected_size, actual_size, actual_sha256, detected_at, checked_at) "
				 + "VALUES ((SELECT id FROM repositories WHERE name = 'heal'), 'heal.txt', ?, 'digest', ?, ?, ?, now(), now())")) {
			statement.setString(1, sha256);
			statement.setLong(2, damaged.length);
			statement.setLong(3, damaged.length);
			statement.setString(4, damagedSha256);
			statement.executeUpdate();
		}
		try {
			// An export carries the damaged content as it is stored and says so
			JsonNode warned = this.export("{\"kind\":\"repositories\",\"repositories\":[\"heal\"]}");
			assertTrue(warned.get("warnings").toString().contains("reports the file heal.txt of generic/heal as digest"), warned.toString());
			this.expect(204, this.source, "DELETE", "/api/backups/" + warned.get("id").asString(), this.admin, null);

			// An import of the earlier archive replaces the damaged blob with its verified copy, even if the repository itself is skipped
			JsonNode report = this.importArchive(this.source, this.admin, archive.get("id").asString(), "{\"conflict\":\"skip\"}");
			assertEquals("completed", report.get("status").asString(), report.toString());
			assertTrue(report.get("warnings").toString().contains("replaced with the verified copy"), report.toString());
			assertArrayEquals(content.getBytes(StandardCharsets.UTF_8), Files.readAllBytes(blob));
			assertEquals(content, this.expect(200, this.source, "GET", "/generic/heal/heal.txt", this.admin, null).body());
		} finally {
			try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()); Statement statement = connection.createStatement()) {
				statement.executeUpdate("DELETE FROM integrity_problems WHERE repository = (SELECT id FROM repositories WHERE name = 'heal')");
			}
			this.expect(204, this.source, "DELETE", "/api/backups/" + archive.get("id").asString(), this.admin, null);
		}
	}

	@Test
	void importsWarnAboutRepositoriesOverTheirQuota() throws Exception {
		this.expect(201, this.source, "POST", "/api/repositories", this.admin, "{\"name\":\"quota-src\",\"type\":\"generic\"}");
		this.expect(201, this.source, "PUT", "/generic/quota-src/big.bin", this.admin, "x".repeat(5000));
		// The quota is lowered below the stored files, an import writes its rows without the checks of an upload
		this.expect(200, this.source, "PATCH", "/api/repositories/generic/quota-src/settings", this.admin, "{\"storage.max-size\":1000}");
		JsonNode archive = this.export("{\"kind\":\"repositories\",\"repositories\":[\"quota-src\"]}");
		JsonNode report = this.importArchive(this.source, this.admin, archive.get("id").asString(), "{\"conflict\":\"rename\"}");
		assertEquals("completed", report.get("status").asString(), report.toString());
		String target = actions(report).get("generic/quota-src").substring("renamed:".length());
		assertTrue(report.get("warnings").toString().contains("The repository " + target + " holds 5000 bytes after the import, more than its storage quota of 1000 bytes"), report.toString());
		this.expect(204, this.source, "DELETE", "/api/backups/" + archive.get("id").asString(), this.admin, null);
	}

	@Test
	void theSizeOfAnExportIsEstimatedBeforeItStarts() throws Exception {
		JsonNode estimate = Json.parse(this.expect(200, this.source, "POST", "/api/backups/estimate", this.admin, "{\"kind\":\"repositories\",\"repositories\":[\"files\"]}").body());
		assertTrue(estimate.get("blobs").asLong() > 0, estimate.toString());
		assertTrue(estimate.get("blobBytes").asLong() > 0, estimate.toString());
		assertTrue(estimate.get("freeBytes").asLong() > 0, estimate.toString());
		JsonNode full = Json.parse(this.expect(200, this.source, "POST", "/api/backups/estimate", this.admin, "{\"kind\":\"full\"}").body());
		assertTrue(full.get("blobBytes").asLong() >= estimate.get("blobBytes").asLong(), full.toString());
		this.expect(400, this.source, "POST", "/api/backups/estimate", this.admin, "{\"kind\":\"repositories\",\"repositories\":[\"missing\"]}");
	}

	@Test
	void anArchiveIsUploadedWithoutALength() throws Exception {
		// A chunked upload declares no length, it is copied up to the free space of the disk and accepted as any other upload
		JsonNode archive = this.export("{\"kind\":\"repositories\",\"repositories\":[\"files\"]}");
		byte[] bytes = this.download(this.source, "/api/backups/" + archive.get("id").asString() + "/download", this.admin);
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base(this.source) + "/api/backups/upload"))
			.POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(bytes))).header("Authorization", this.admin).header("Content-Type", "application/octet-stream").build();
		JsonNode uploaded = Json.parse(this.expect(201, this.client.send(request, HttpResponse.BodyHandlers.ofString())).body());
		assertEquals(bytes.length, uploaded.get("size").asLong());
		assertEquals("repositories", uploaded.get("kind").asString());
		this.expect(204, this.source, "DELETE", "/api/backups/" + uploaded.get("id").asString(), this.admin, null);
		this.expect(204, this.source, "DELETE", "/api/backups/" + archive.get("id").asString(), this.admin, null);
	}

	@Test
	void scheduledBackupsKeepTheNewest() throws Exception {
		this.expect(200, this.source, "PATCH", "/api/settings", this.admin, "{\"backup.keep\": 1, \"backup.repositories\": \"files\"}");
		for (int run = 0; run < 2; run++) {
			this.expect(202, this.source, "POST", "/api/jobs/backup/run", this.admin, null);
			for (int attempt = 0; attempt < 300; attempt++) {
				JsonNode job = null;
				for (JsonNode candidate : Json.parse(this.expect(200, this.source, "GET", "/api/jobs", this.admin, null).body())) {
					if ("backup".equals(candidate.get("name").asString())) {
						job = candidate;
					}
				}
				if (Objects.requireNonNull(job).get("runningSince").isNull() && !job.get("lastRun").isNull()) {
					assertTrue(job.get("lastRun").get("success").asBoolean(), job.toString());
					break;
				}
				Thread.sleep(100);
			}
		}
		JsonNode list = Json.parse(this.expect(200, this.source, "GET", "/api/backups", this.admin, null).body());
		List<JsonNode> scheduled = new ArrayList<>();
		list.get("archives").forEach(archive -> {
			if ("schedule".equals(archive.get("origin").asString())) {
				scheduled.add(archive);
			}
		});
		assertEquals(1, scheduled.size(), list.toString());
		assertEquals(List.of("files"), scheduled.getFirst().get("manifest").get("repositories").valueStream().map(repository -> repository.get("name").asString()).toList());
		assertTrue(Files.exists(sourceStorage.resolve("backups").resolve(scheduled.getFirst().get("id").asString() + ".archive")));
		this.expect(200, this.source, "PATCH", "/api/settings", this.admin, "{\"backup.keep\": null, \"backup.repositories\": null}");
	}
}
