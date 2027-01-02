package net.luis.artifactory;

import net.luis.artifactory.config.*;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.utils.io.database.exception.SqlException;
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
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the retention jobs through the real server against a PostgreSQL container, skipped if docker is not available.<br>
 * The age of stored content is set back in the database, so the rules that depend on the age apply without waiting.<br>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RetentionIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";
	private static final String ADMIN = "Basic " + Base64.getEncoder().encodeToString(("admin:" + ADMIN_PASSWORD).getBytes(StandardCharsets.UTF_8));
	private static final String MANIFEST_TYPE = "application/vnd.oci.image.manifest.v1+json";
	private static final String INDEX_TYPE = "application/vnd.oci.image.index.v1+json";

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path storage;

	private final HttpClient client = HttpClient.newHttpClient();
	private Application.Server server;
	private String base;

	private static String sha256(byte[] data) throws Exception {
		return "sha256:" + HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
	}

	private static String npmPublishBody(String name, String version) {
		byte[] tarball = ("tarball of " + version).getBytes(StandardCharsets.UTF_8);
		String data = Base64.getEncoder().encodeToString(tarball);
		return "{\"name\":\"" + name + "\",\"versions\":{\"" + version + "\":{\"name\":\"" + name + "\",\"version\":\"" + version + "\"}}," +
			"\"dist-tags\":{\"latest\":\"" + version + "\"},\"_attachments\":{\"" + name + "-" + version + ".tgz\":{\"data\":\"" + data + "\",\"length\":" + tarball.length + "}}}";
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
		String control = "Package: " + name + "\nVersion: " + version + "\nArchitecture: all\nMaintainer: Tests <tests@example.com>\nDescription: test package\n";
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
		deb.writeBytes(arMember("data.tar.gz", version.getBytes(StandardCharsets.UTF_8)));
		return deb.toByteArray();
	}
	
	private static Set<String> keys(JsonNode settings) {
		Set<String> keys = new HashSet<>();
		settings.forEach(setting -> keys.add(setting.get("key").asString()));
		return keys;
	}

	@BeforeAll
	void start() throws Exception {
		int port;
		try (ServerSocket socket = new ServerSocket(0)) {
			port = socket.getLocalPort();
		}
		ServerConfig config = ServerConfig.from(Env.of(Map.of(EnvKeys.PORT, String.valueOf(port), EnvKeys.STORAGE_PATH, storage.toString(), EnvKeys.ADMIN_PASSWORD, ADMIN_PASSWORD)));
		this.server = Application.start(config, new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), new MailSender() {
			@Override
			public boolean available() {
				return false;
			}

			@Override
			public void send(String to, net.luis.artifactory.mail.Mail mail) {}
		});
		this.base = "http://localhost:" + this.server.port();
		// A changed interval reschedules a job that never ran one interval from now, so no scheduled run interferes with the runs started by the tests
		HttpResponse<String> intervals = this.send("PATCH", "/api/settings", "{\"jobs.maintenance.interval\":10080,\"jobs.oci-untagged-cleanup.interval\":10080,"
			+ "\"jobs.remote-cache-expiry.interval\":10080,\"jobs.version-retention.interval\":10080}");
		assertEquals(200, intervals.statusCode(), intervals.body());
		for (String repository : List.of("{\"name\":\"oci-local\",\"type\":\"oci\"}", "{\"name\":\"maven-local\",\"type\":\"maven\"}", "{\"name\":\"npm-local\",\"type\":\"npm\"}",
			"{\"name\":\"files-up\",\"type\":\"generic\",\"publicRead\":true}", "{\"name\":\"files-local\",\"type\":\"generic\"}",
			"{\"name\":\"npm-group\",\"type\":\"npm\",\"members\":[\"npm-local\"]}", "{\"name\":\"oci-repush\",\"type\":\"oci\"}",
			"{\"name\":\"deb-local\",\"type\":\"debian\"}", "{\"name\":\"npm-broken\",\"type\":\"npm\"}")) {
			HttpResponse<String> created = this.send("POST", "/api/repositories", repository);
			assertEquals(201, created.statusCode(), created.body());
		}
		HttpResponse<String> remote = this.send("POST", "/api/repositories", "{\"name\":\"files-remote\",\"type\":\"generic\",\"remote\":{\"url\":\"" + this.base + "/generic/files-up\",\"cacheEnabled\":true}}");
		assertEquals(201, remote.statusCode(), remote.body());
	}

	@AfterAll
	void stop() {
		if (this.server != null) {
			this.server.stop();
		}
	}

	@Test
	void jobSettingsOnlyApplyToTheirRepositories() throws Exception {
		Set<String> oci = keys(this.settings("oci-local"));
		assertTrue(oci.containsAll(Set.of("jobs.oci-untagged-cleanup.enabled", "jobs.oci-untagged-cleanup.dry-run", "jobs.oci-untagged-cleanup.min-age")), oci.toString());
		assertFalse(oci.contains("jobs.version-retention.enabled"), "the manifests of OCI repositories are cleaned by their own job");
		assertFalse(oci.contains("jobs.remote-cache-expiry.enabled"));
		assertTrue(oci.contains("storage.max-size"), "settings without a scope apply to every repository");

		Set<String> maven = keys(this.settings("maven-local"));
		assertTrue(maven.containsAll(Set.of("jobs.version-retention.keep-last", "jobs.version-retention.snapshot-builds", "jobs.version-retention.snapshot-max-age")), maven.toString());
		Set<String> npm = keys(this.settings("npm-local"));
		assertTrue(npm.containsAll(Set.of("jobs.version-retention.enabled", "jobs.version-retention.keep-patterns")), npm.toString());
		assertFalse(npm.contains("jobs.version-retention.snapshot-builds"), "the snapshot settings only apply to Maven repositories");
		assertFalse(npm.contains("jobs.oci-untagged-cleanup.enabled"));
		assertFalse(keys(this.settings("files-local")).contains("jobs.version-retention.enabled"), "generic repositories have no versions");

		Set<String> remote = keys(this.settings("files-remote"));
		assertTrue(remote.containsAll(Set.of("jobs.remote-cache-expiry.enabled", "jobs.remote-cache-expiry.max-idle", "jobs.remote-cache-expiry.max-size")), remote.toString());
		assertFalse(remote.contains("jobs.version-retention.enabled"));
		assertTrue(keys(this.settings("npm-group")).stream().noneMatch(key -> key.startsWith("jobs.")), "nothing is ever deleted in a virtual repository directly");

		for (JsonNode setting : this.settings("npm-local")) {
			String key = setting.get("key").asString();
			if (key.equals("jobs.version-retention.enabled")) {
				assertFalse(setting.get("value").asBoolean(), "the job is disabled for every repository by default");
			} else if (key.equals("jobs.version-retention.dry-run")) {
				assertTrue(setting.get("value").asBoolean(), "the job starts as a dry run");
			}
		}

		HttpResponse<String> rejected = this.send("PATCH", "/api/repositories/oci/oci-local/settings", "{\"jobs.version-retention.enabled\":true}");
		assertEquals(400, rejected.statusCode(), rejected.body());
		assertTrue(rejected.body().contains("does not apply"), rejected.body());
		assertEquals(400, this.send("PATCH", "/api/repositories/npm/npm-local/settings", "{\"jobs.version-retention.snapshot-builds\":1}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/repositories/npm/npm-group/settings", "{\"jobs.version-retention.enabled\":true}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/repositories/generic/files-local/settings", "{\"jobs.version-retention.keep-patterns\":\"1.0 2.0\"}").statusCode());
		assertEquals(400, this.send("PATCH", "/api/repositories/npm/npm-local/settings", "{\"jobs.version-retention.keep-patterns\":\"1.0 2.0\"}").statusCode(), "the patterns are validated");
	}

	@Test
	void untaggedOciManifestsAreDeletedAndTheirLayersFreed() throws Exception {
		byte[] config = "{}".getBytes(StandardCharsets.UTF_8);
		byte[] shared = "shared-layer".getBytes(StandardCharsets.UTF_8);
		byte[] exclusive = "exclusive-layer".getBytes(StandardCharsets.UTF_8);
		for (byte[] blob : List.of(config, shared, exclusive)) {
			assertEquals(201, this.sendBytes("POST", "/v2/oci-local/app/blobs/uploads/?digest=" + sha256(blob), null, blob).statusCode());
		}
		String tagged = this.pushManifest("v1", this.manifest(config, shared, null, "tagged"));
		String untagged = this.pushManifest(null, this.manifest(config, exclusive, null, "untagged"));
		String child = this.pushManifest(null, this.manifest(config, shared, null, "child"));
		String index = "{\"schemaVersion\":2,\"mediaType\":\"" + INDEX_TYPE + "\",\"manifests\":[{\"mediaType\":\"" + MANIFEST_TYPE + "\",\"digest\":\"" + child + "\",\"size\":1}]}";
		String indexDigest = sha256(index.getBytes(StandardCharsets.UTF_8));
		assertEquals(201, this.sendBytes("PUT", "/v2/oci-local/app/manifests/multi", INDEX_TYPE, index.getBytes(StandardCharsets.UTF_8)).statusCode());
		String referrer = this.pushManifest(null, this.manifest(config, shared, tagged, "signature"));
		String young = this.pushManifest(null, this.manifest(config, shared, null, "young"));
		this.age("oci-local", 10);
		this.sql("UPDATE files SET created_at = now() WHERE repository = (SELECT id FROM repositories WHERE name = 'oci-local') AND path = 'app/manifests/sha256/" + young.substring(7) + "'");
		this.sql("UPDATE package_versions SET created_at = now() WHERE repository = (SELECT id FROM repositories WHERE name = 'oci-local') AND version = '" + young + "'");

		assertEquals(200, this.send("PATCH", "/api/repositories/oci/oci-local/settings", "{\"jobs.oci-untagged-cleanup.enabled\":true}").statusCode());
		JsonNode dryRun = this.runJob("oci-untagged-cleanup");
		assertTrue(dryRun.get("success").asBoolean(), dryRun.toString());
		String summary = dryRun.get("summary").asString();
		assertTrue(summary.contains("oci/oci-local (dry run): 1 "), summary);
		assertTrue(summary.contains("app@" + untagged.substring(0, 19)), summary);
		assertEquals(200, this.send("GET", "/v2/oci-local/app/manifests/" + untagged, null).statusCode(), "a dry run deletes nothing");

		assertEquals(200, this.send("PATCH", "/api/repositories/oci/oci-local/settings", "{\"jobs.oci-untagged-cleanup.dry-run\":false}").statusCode());
		JsonNode run = this.runJob("oci-untagged-cleanup");
		assertTrue(run.get("success").asBoolean(), run.toString());
		assertTrue(run.get("summary").asString().contains("oci/oci-local: 1 "), run.toString());
		assertTrue(run.get("summary").asString().contains("The blob garbage collection of the cleaned repositories deleted 1 unreferenced blobs"), run.toString());
		assertEquals(404, this.send("GET", "/v2/oci-local/app/manifests/" + untagged, null).statusCode());
		for (String kept : List.of(tagged, child, indexDigest, referrer, young)) {
			assertEquals(200, this.send("GET", "/v2/oci-local/app/manifests/" + kept, null).statusCode(), "kept: " + kept);
		}
		assertEquals(200, this.send("GET", "/v2/oci-local/app/manifests/v1", null).statusCode());
		assertEquals(404, this.send("HEAD", "/v2/oci-local/app/blobs/" + sha256(exclusive), null).statusCode(), "the layer only the deleted manifest referenced is freed in the same run");
		assertEquals(200, this.send("HEAD", "/v2/oci-local/app/blobs/" + sha256(shared), null).statusCode());
		JsonNode audit = Json.parse(this.send("GET", "/api/audit?action=package.delete&repository=oci-local", null).body());
		assertEquals("app@" + untagged, audit.get(0).get("target").asString());
		assertTrue(audit.get(0).get("detail").asString().startsWith("deleted by the job oci-untagged-cleanup"), audit.toString());
	}

	@Test
	void oldVersionsAreDeletedExceptTheProtectedOnes() throws Exception {
		for (String version : List.of("1.0.0", "1.1.0", "1.2.0", "1.3.0", "1.4.0")) {
			assertEquals(201, this.send("PUT", "/npm/npm-local/lib", npmPublishBody("lib", version)).statusCode());
		}
		assertEquals(200, this.send("PUT", "/npm/npm-local/-/package/lib/dist-tags/stable", "\"1.0.0\"").statusCode());
		assertEquals(200, this.send("PATCH", "/api/repositories/npm/npm-local/settings",
			"{\"jobs.version-retention.enabled\":true,\"jobs.version-retention.keep-last\":1,\"jobs.version-retention.keep-patterns\":\"1.2.*\"}").statusCode());

		assertEquals(Boolean.TRUE, this.jobRepositories("version-retention").get("npm-local"), "the job lists the repository it is switched on for, in a dry run");
		JsonNode dryRun = this.runJob("version-retention");
		assertTrue(dryRun.get("summary").asString().contains("npm-local (dry run): 2 "), dryRun.toString());
		assertEquals(5, this.versions("npm-local", "lib").size(), "a dry run deletes nothing");

		assertEquals(200, this.send("PATCH", "/api/repositories/npm/npm-local/settings", "{\"jobs.version-retention.dry-run\":false}").statusCode());
		assertEquals(Boolean.FALSE, this.jobRepositories("version-retention").get("npm-local"));
		JsonNode run = this.runJob("version-retention");
		assertTrue(run.get("success").asBoolean(), run.toString());
		assertTrue(run.get("summary").asString().contains("npm-local: 2 "), run.toString());
		assertEquals(Set.of("1.0.0", "1.2.0", "1.4.0"), this.versions("npm-local", "lib"), "the tagged, the matching and the newest version are kept");
		JsonNode packument = Json.parse(this.send("GET", "/npm/npm-local/lib", null).body());
		assertFalse(packument.get("versions").has("1.1.0"), "the packument is generated from the remaining versions");
		assertEquals(404, this.send("GET", "/npm/npm-local/lib/-/lib-1.1.0.tgz", null).statusCode());
		assertEquals("1.4.0", packument.get("dist-tags").get("latest").asString());
		assertEquals(Set.of("lib@1.1.0", "lib@1.3.0"), this.auditTargets("npm-local"));
	}

	@Test
	void mavenSnapshotBuildsAndStaleSnapshotsAreDeleted() throws Exception {
		String folder = "/maven/maven-local/net/example/lib/";
		for (int build = 1; build <= 4; build++) {
			String name = "lib-1.0-20261201.12000" + build + "-" + build;
			assertEquals(201, this.send("PUT", folder + "1.0-SNAPSHOT/" + name + ".jar", "jar " + build).statusCode());
			assertEquals(201, this.send("PUT", folder + "1.0-SNAPSHOT/" + name + ".pom", "pom " + build).statusCode());
		}
		assertEquals(201, this.send("PUT", folder + "0.9-SNAPSHOT/lib-0.9-20250101.120000-1.jar", "stale").statusCode());
		assertEquals(201, this.send("PUT", folder + "0.5/lib-0.5.jar", "release").statusCode());
		this.sql("UPDATE files SET created_at = now() - interval '40 days' WHERE repository = (SELECT id FROM repositories WHERE name = 'maven-local') AND (version = '0.9-SNAPSHOT' OR version = '0.5')");
		this.sql("UPDATE package_versions SET created_at = now() - interval '40 days' WHERE repository = (SELECT id FROM repositories WHERE name = 'maven-local') AND (version = '0.9-SNAPSHOT' OR version = '0.5')");
		assertEquals(200, this.send("PATCH", "/api/repositories/maven/maven-local/settings",
			"{\"jobs.version-retention.enabled\":true,\"jobs.version-retention.dry-run\":false,\"jobs.version-retention.snapshot-builds\":2}").statusCode());

		JsonNode run = this.runJob("version-retention");
		assertTrue(run.get("success").asBoolean(), run.toString());
		assertTrue(run.get("summary").asString().contains("maven-local: 3 "), run.toString());
		assertEquals(404, this.send("GET", folder + "1.0-SNAPSHOT/lib-1.0-20261201.120001-1.jar", null).statusCode());
		assertEquals(404, this.send("GET", folder + "1.0-SNAPSHOT/lib-1.0-20261201.120002-2.pom", null).statusCode());
		assertEquals("jar 3", this.send("GET", folder + "1.0-SNAPSHOT/lib-1.0-20261201.120003-3.jar", null).body());
		assertEquals("jar 4", this.send("GET", folder + "1.0-SNAPSHOT/lib-1.0-SNAPSHOT.jar", null).body(), "the newest build is still resolved");
		String metadata = this.send("GET", folder + "1.0-SNAPSHOT/maven-metadata.xml", null).body();
		assertTrue(metadata.contains("<buildNumber>4</buildNumber>"), metadata);
		assertEquals(404, this.send("GET", folder + "0.9-SNAPSHOT/lib-0.9-20250101.120000-1.jar", null).statusCode(), "a snapshot without a build for 30 days is deleted");
		assertEquals("release", this.send("GET", folder + "0.5/lib-0.5.jar", null).body(), "the newest release is kept");
		String versions = this.send("GET", folder + "maven-metadata.xml", null).body();
		assertFalse(versions.contains("0.9-SNAPSHOT"), versions);
	}

	@Test
	void idleCachedFilesExpireAndTheCacheIsKeptBelowItsMaximumSize() throws Exception {
		for (String name : List.of("a.txt", "b.txt", "c.txt")) {
			assertEquals(201, this.send("PUT", "/generic/files-up/" + name, "content of " + name).statusCode());
			assertEquals("content of " + name, this.send("GET", "/generic/files-remote/" + name, null).body());
		}
		this.server.services().downloads().flush();
		this.age("files-remote", 40);
		this.sql("UPDATE download_stats SET last_downloaded_at = now() - interval '40 days' WHERE repository = (SELECT id FROM repositories WHERE name = 'files-remote')");
		this.sql("UPDATE cache_accesses SET last_accessed_at = now() - interval '40 days' WHERE repository = (SELECT id FROM repositories WHERE name = 'files-remote')");
		assertEquals(200, this.send("GET", "/generic/files-remote/a.txt", null).statusCode());
		assertEquals(200, this.send("HEAD", "/generic/files-remote/c.txt", null).statusCode());
		
		assertEquals(200, this.send("PATCH", "/api/repositories/generic/files-remote/settings", "{\"jobs.remote-cache-expiry.enabled\":true,\"jobs.remote-cache-expiry.dry-run\":false}").statusCode());
		JsonNode run = this.runJob("remote-cache-expiry");
		assertTrue(run.get("success").asBoolean(), run.toString());
		assertTrue(run.get("summary").asString().startsWith("Deleted 1 cached files"), run.toString());
		assertEquals(Set.of("a.txt", "c.txt"), this.cachedFiles(), "a download and a HEAD request both keep a cached file");
		assertEquals(Set.of("b.txt"), this.auditTargets("files-remote"));
		
		assertEquals("content of b.txt", this.send("GET", "/generic/files-remote/b.txt", null).body(), "an expired file is fetched again");
		this.server.services().downloads().flush();
		for (String statement : List.of("UPDATE download_stats SET last_downloaded_at = now() - interval '%s' WHERE repository = (SELECT id FROM repositories WHERE name = 'files-remote') AND path = '%s'",
			"UPDATE cache_accesses SET last_accessed_at = now() - interval '%s' WHERE repository = (SELECT id FROM repositories WHERE name = 'files-remote') AND path = '%s'")) {
			this.sql(String.format(statement, "2 days", "a.txt"));
			this.sql(String.format(statement, "1 day", "c.txt"));
		}
		assertEquals(200, this.send("PATCH", "/api/repositories/generic/files-remote/settings", "{\"jobs.remote-cache-expiry.max-idle\":0,\"jobs.remote-cache-expiry.max-size\":16}").statusCode());
		run = this.runJob("remote-cache-expiry");
		assertTrue(run.get("summary").asString().contains("files-remote: 2 (32 B) a.txt, c.txt"), run.toString());
		assertEquals(Set.of("b.txt"), this.cachedFiles(), "the least recently used files are evicted");
		assertEquals(200, this.send("GET", "/generic/files-up/a.txt", null).statusCode(), "only the cache is touched, never the upstream");
	}
	
	@Test
	void aPushOfAStoredManifestRestartsItsMinimumAge() throws Exception {
		byte[] config = "{}".getBytes(StandardCharsets.UTF_8);
		byte[] layer = "repush-layer".getBytes(StandardCharsets.UTF_8);
		for (byte[] blob : List.of(config, layer)) {
			assertEquals(201, this.sendBytes("POST", "/v2/oci-repush/app/blobs/uploads/?digest=" + sha256(blob), null, blob).statusCode());
		}
		String repushed = this.pushManifest("oci-repush", null, this.manifest(config, layer, null, "repushed"));
		String forgotten = this.pushManifest("oci-repush", null, this.manifest(config, layer, null, "forgotten"));
		this.age("oci-repush", 10);
		this.pushManifest("oci-repush", null, this.manifest(config, layer, null, "repushed"));
		
		assertEquals(200, this.send("PATCH", "/api/repositories/oci/oci-repush/settings", "{\"jobs.oci-untagged-cleanup.enabled\":true,\"jobs.oci-untagged-cleanup.dry-run\":false}").statusCode());
		JsonNode run = this.runJob("oci-untagged-cleanup");
		assertTrue(run.get("summary").asString().contains("oci-repush: 1 "), run.toString());
		assertEquals(404, this.send("GET", "/v2/oci-repush/app/manifests/" + forgotten, null).statusCode());
		assertEquals(200, this.send("GET", "/v2/oci-repush/app/manifests/" + repushed, null).statusCode(), "the push of the stored manifest restarted its minimum age");
	}
	
	@Test
	void debianVersionsAreRetainedPerDistribution() throws Exception {
		assertEquals(201, this.sendBytes("PUT", "/debian/deb-local/pool/old/main/upload.deb", null, deb("tool", "1.0-1")).statusCode());
		assertEquals(201, this.sendBytes("PUT", "/debian/deb-local/pool/stable/main/upload.deb", null, deb("tool", "1.0-1")).statusCode());
		assertEquals(201, this.sendBytes("PUT", "/debian/deb-local/pool/stable/main/upload.deb", null, deb("tool", "2.0-1")).statusCode());
		assertEquals(200, this.send("PATCH", "/api/repositories/debian/deb-local/settings",
			"{\"jobs.version-retention.enabled\":true,\"jobs.version-retention.dry-run\":false,\"jobs.version-retention.keep-last\":1}").statusCode());
		
		JsonNode run = this.runJob("version-retention");
		assertTrue(run.get("success").asBoolean(), run.toString());
		assertTrue(run.get("summary").asString().contains("deb-local: 1 ") && run.get("summary").asString().contains("tool 1.0-1 (stable/main)"), run.toString());
		assertEquals(404, this.send("GET", "/debian/deb-local/pool/stable/main/t/tool/tool_1.0-1_all.deb", null).statusCode());
		assertEquals(200, this.send("GET", "/debian/deb-local/pool/old/main/t/tool/tool_1.0-1_all.deb", null).statusCode(),
			"a newer version in another distribution does not remove the package from this one");
		assertEquals(200, this.send("GET", "/debian/deb-local/pool/stable/main/t/tool/tool_2.0-1_all.deb", null).statusCode());
		assertEquals(Set.of("1.0-1", "2.0-1"), this.versions("deb-local", "tool"), "the version stays while a distribution still has a file of it");
		String packages = this.send("GET", "/debian/deb-local/dists/stable/main/binary-all/Packages", null).body();
		assertFalse(packages.contains("Version: 1.0-1"), packages);
		assertTrue(this.send("GET", "/debian/deb-local/dists/old/main/binary-all/Packages", null).body().contains("Version: 1.0-1"));
	}
	
	@Test
	void anInvalidStoredSettingOnlySkipsItsRepository() throws Exception {
		assertEquals(201, this.send("PUT", "/npm/npm-broken/broken", npmPublishBody("broken", "1.0.0")).statusCode());
		assertEquals(201, this.send("PUT", "/npm/npm-broken/broken", npmPublishBody("broken", "2.0.0")).statusCode());
		// Written past the validation, like a value stored before the validation of the patterns was stricter
		for (String setting : List.of("jobs.version-retention.enabled', 'true", "jobs.version-retention.dry-run', 'false", "jobs.version-retention.keep-last', '1",
			"jobs.version-retention.keep-patterns', '1.0 2.0")) {
			this.sql("INSERT INTO repository_settings (repository, setting_key, setting_value, updated_at) VALUES ((SELECT id FROM repositories WHERE name = 'npm-broken'), '" + setting + "', now())");
		}
		this.server.services().repositorySettings().evict(this.id("npm-broken"));
		JsonNode run = this.runJob("version-retention");
		assertTrue(run.get("success").asBoolean(), run.toString());
		assertTrue(run.get("summary").asString().contains("Skipped npm/npm-broken, its settings are invalid"), run.toString());
		assertEquals(Set.of("1.0.0", "2.0.0"), this.versions("npm-broken", "broken"), "a broken keep pattern never means keeping nothing");
	}
	
	private String manifest(byte[] config, byte[] layer, String subject, String annotation) throws Exception {
		return "{\"schemaVersion\":2,\"mediaType\":\"" + MANIFEST_TYPE + "\"," +
			"\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"" + sha256(config) + "\",\"size\":" + config.length + "}," +
			"\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar\",\"digest\":\"" + sha256(layer) + "\",\"size\":" + layer.length + "}]," +
			(subject == null ? "" : "\"subject\":{\"mediaType\":\"" + MANIFEST_TYPE + "\",\"digest\":\"" + subject + "\",\"size\":1},") +
			"\"annotations\":{\"name\":\"" + annotation + "\"}}";
	}

	/**
	 * Pushes a manifest by tag, or by digest if the tag is null.<br>
	 */
	private String pushManifest(String tag, String manifest) throws Exception {
		return this.pushManifest("oci-local", tag, manifest);
	}
	
	private String pushManifest(String repository, String tag, String manifest) throws Exception {
		byte[] body = manifest.getBytes(StandardCharsets.UTF_8);
		String digest = sha256(body);
		HttpResponse<String> pushed = this.sendBytes("PUT", "/v2/" + repository + "/app/manifests/" + (tag == null ? digest : tag), MANIFEST_TYPE, body);
		assertEquals(201, pushed.statusCode(), pushed.body());
		return digest;
	}

	@Test
	void anUploadWaitsForTheDeletionOfItsVersionAndRecreatesIt() throws Exception {
		assertEquals(201, this.send("POST", "/api/repositories", "{\"name\":\"maven-race\",\"type\":\"maven\"}").statusCode());
		String folder = "/maven/maven-race/org/example/race/1.0/";
		String packageName = "org.example:race";
		assertEquals(201, this.send("PUT", folder + "race-1.0.jar", "jar").statusCode());
		Services services = this.server.services();
		CountDownLatch locked = new CountDownLatch(1);
		AtomicBoolean waited = new AtomicBoolean();
		// The steps of the retention job: the versions are locked, the files read and deleted and the version deleted once none of its files is left
		CompletableFuture<Void> deletion = CompletableFuture.runAsync(() -> {
			try {
				services.artifacts().transaction(work -> {
					services.packages().lockVersions(work, this.id("maven-race"), packageName);
					locked.countDown();
					waited.set(this.awaitLockWait());
					for (FileEntity file : services.artifacts().listByVersion(work, this.id("maven-race"), packageName, "1.0")) {
						services.artifacts().delete(work, this.id("maven-race"), file.path());
					}
					if (services.artifacts().listByVersion(work, this.id("maven-race"), packageName, "1.0").isEmpty()) {
						services.packages().delete(work, this.id("maven-race"), packageName, "1.0");
					}
					return null;
				});
			} catch (SqlException e) {
				throw new CompletionException(e);
			}
		});
		assertTrue(locked.await(10, TimeUnit.SECONDS));
		CompletableFuture<HttpResponse<String>> upload = CompletableFuture.supplyAsync(() -> {
			try {
				return this.send("PUT", folder + "race-1.0.pom", "pom");
			} catch (IOException | InterruptedException e) {
				throw new CompletionException(e);
			}
		});
		deletion.get(30, TimeUnit.SECONDS);
		assertEquals(201, upload.get(30, TimeUnit.SECONDS).statusCode());
		assertTrue(waited.get(), "the upload waits for the lock of the version until the deletion is committed");
		assertNotNull(services.packages().get(this.id("maven-race"), packageName, "1.0"), "the upload recreates the version it waited for");
		assertEquals(List.of("org/example/race/1.0/race-1.0.pom"), services.artifacts().listByVersion(this.id("maven-race"), packageName, "1.0").stream().map(FileEntity::path).toList());
	}
	
	@Test
	void theRetentionJobWaitsForAnUploadToTheVersionAndSeesItsFile() throws Exception {
		assertEquals(201, this.send("POST", "/api/repositories", "{\"name\":\"maven-race-job\",\"type\":\"maven\"}").statusCode());
		String folder = "/maven/maven-race-job/org/example/job/";
		String packageName = "org.example:job";
		assertEquals(201, this.send("PUT", folder + "1.0/job-1.0.jar", "old").statusCode());
		assertEquals(201, this.send("PUT", folder + "2.0/job-2.0.jar", "new").statusCode());
		this.age("maven-race-job", 40);
		this.sql("UPDATE package_versions SET created_at = now() WHERE repository = (SELECT id FROM repositories WHERE name = 'maven-race-job') AND version = '2.0'");
		assertEquals(200, this.send("PATCH", "/api/repositories/maven/maven-race-job/settings",
			"{\"jobs.version-retention.enabled\":true,\"jobs.version-retention.dry-run\":false,\"jobs.version-retention.keep-last\":1}").statusCode());
		Services services = this.server.services();
		StoredBlob blob = services.artifacts().upload("sources".getBytes(StandardCharsets.UTF_8));
		CountDownLatch recorded = new CountDownLatch(1);
		CountDownLatch release = new CountDownLatch(1);
		// An upload of another file of the old version that is not committed yet while the job starts
		CompletableFuture<Void> upload = CompletableFuture.runAsync(() -> {
			try {
				services.artifacts().transaction(work -> {
					services.artifacts().put(work, this.id("maven-race-job"), "org/example/job/1.0/job-1.0-sources.jar", blob, "application/java-archive", packageName, "1.0", null, "admin");
					services.packages().ensure(work, this.id("maven-race-job"), packageName, "1.0", "{}", "admin");
					recorded.countDown();
					try {
						release.await(30, TimeUnit.SECONDS);
					} catch (InterruptedException e) {
						throw new IllegalStateException(e);
					}
					return null;
				});
			} catch (SqlException e) {
				throw new CompletionException(e);
			}
		});
		assertTrue(recorded.await(10, TimeUnit.SECONDS));
		String previous = this.lastRunStart("version-retention");
		assertEquals(202, this.send("POST", "/api/jobs/version-retention/run", null).statusCode());
		boolean waited = this.awaitLockWait();
		release.countDown();
		upload.get(30, TimeUnit.SECONDS);
		JsonNode run = this.awaitRun("version-retention", previous);
		assertTrue(run.get("success").asBoolean(), run.toString());
		assertTrue(waited, "the job waits for the lock the upload holds on the version");
		List<FileEntity> files = services.artifacts().listByVersion(this.id("maven-race-job"), packageName, "1.0");
		boolean kept = services.packages().get(this.id("maven-race-job"), packageName, "1.0") != null;
		assertEquals(kept, !files.isEmpty(), "a file is never left without its version: " + files);
		assertFalse(kept, "the job read the files after the upload was committed and deleted the version with all of them");
		assertNotNull(services.packages().get(this.id("maven-race-job"), packageName, "2.0"));
	}
	
	/**
	 * Waits until a connection of the database waits for a lock, e.g. an upload for the lock of its version.<br>
	 *
	 * @return Whether one did within ten seconds
	 */
	private boolean awaitLockWait() {
		try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
			 PreparedStatement statement = connection.prepareStatement("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()")) {
			for (int attempt = 0; attempt < 100; attempt++) {
				try (ResultSet result = statement.executeQuery()) {
					if (result.next() && result.getLong(1) > 0) {
						return true;
					}
				}
				Thread.sleep(100);
			}
			return false;
		} catch (SQLException | InterruptedException e) {
			throw new IllegalStateException(e);
		}
	}
	
	/**
	 * Sets the creation time of all files and versions of a repository back.<br>
	 */
	private void age(String repository, int days) throws SQLException {
		this.sql("UPDATE files SET created_at = now() - interval '" + days + " days' WHERE repository = (SELECT id FROM repositories WHERE name = '" + repository + "')");
		this.sql("UPDATE package_versions SET created_at = now() - interval '" + days + " days' WHERE repository = (SELECT id FROM repositories WHERE name = '" + repository + "')");
	}

	private void sql(String statement) throws SQLException {
		try (Connection connection = DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()); Statement sql = connection.createStatement()) {
			sql.executeUpdate(statement);
		}
	}

	/**
	 * Starts a job and waits for its run to finish.<br>
	 *
	 * @return The run
	 */
	private JsonNode runJob(String name) throws Exception {
		String previous = this.lastRunStart(name);
		HttpResponse<String> started = this.send("POST", "/api/jobs/" + name + "/run", null);
		assertEquals(202, started.statusCode(), started.body());
		return this.awaitRun(name, previous);
	}
	
	/**
	 * The start of the last run of a job, null if it never ran.<br>
	 */
	private String lastRunStart(String name) throws Exception {
		JsonNode before = this.job(name).get("lastRun");
		return before == null || before.isNull() ? null : before.get("startedAt").asString();
	}
	
	/**
	 * Waits for a run of a job that started after the given one to finish.<br>
	 */
	private JsonNode awaitRun(String name, String previous) throws Exception {
		for (int attempt = 0; attempt < 300; attempt++) {
			JsonNode job = this.job(name);
			JsonNode run = job.get("lastRun");
			if (job.get("runningSince").isNull() && run != null && !run.isNull() && !run.get("startedAt").asString().equals(previous)) {
				return run;
			}
			Thread.sleep(100);
		}
		throw new AssertionError("The job " + name + " did not finish");
	}

	private JsonNode job(String name) throws Exception {
		for (JsonNode job : Json.parse(this.send("GET", "/api/jobs", null).body())) {
			if (name.equals(job.get("name").asString())) {
				return job;
			}
		}
		throw new AssertionError("No job " + name);
	}

	/**
	 * The repositories a job is switched on for with whether it runs as a dry run in them.<br>
	 */
	private Map<String, Boolean> jobRepositories(String name) throws Exception {
		Map<String, Boolean> repositories = new HashMap<>();
		this.job(name).get("repositories").forEach(repository -> repositories.put(repository.get("name").asString(), repository.get("dryRun").asBoolean()));
		return repositories;
	}

	private JsonNode settings(String repository) throws Exception {
		HttpResponse<String> response = this.send("GET", TestRepositories.path(this.client, this.base, ADMIN, repository) + "/settings", null);
		assertEquals(200, response.statusCode(), response.body());
		return Json.parse(response.body());
	}

	private String id(String repository) throws SqlException {
		return Objects.requireNonNull(this.server.services().repositories().resolve(repository)).id();
	}

	private Set<String> versions(String repository, String packageName) throws Exception {
		Set<String> versions = new HashSet<>();
		Json.parse(this.send("GET", TestRepositories.path(this.client, this.base, ADMIN, repository) + "/packages/" + packageName, null).body()).get("versions").forEach(version -> versions.add(version.get("version").asString()));
		return versions;
	}

	private Set<String> cachedFiles() throws Exception {
		Set<String> files = new HashSet<>();
		Json.parse(this.send("GET", "/api/repositories/generic/files-remote/tree", null).body()).get("files").forEach(file -> files.add(file.get("path").asString()));
		return files;
	}

	private Set<String> auditTargets(String repository) throws Exception {
		Set<String> targets = new HashSet<>();
		String action = repository.equals("files-remote") ? "artifact.delete" : "package.delete";
		for (JsonNode entry : Json.parse(this.send("GET", "/api/audit?action=" + action + "&repository=" + repository, null).body())) {
			if (entry.get("detail").isString() && entry.get("detail").asString().contains("by the job")) {
				targets.add(entry.get("target").asString());
			}
		}
		return targets;
	}

	private HttpResponse<String> sendBytes(String method, String path, String contentType, byte[] body) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.ofByteArray(body)).header("Authorization", ADMIN);
		if (contentType != null) {
			builder.header("Content-Type", contentType);
		}
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> send(String method, String path, String body) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path))
			.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body))
			.header("Authorization", ADMIN);
		if (body != null) {
			builder.header("Content-Type", "application/json");
		}
		return this.client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
	}
}
