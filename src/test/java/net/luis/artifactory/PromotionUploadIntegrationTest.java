package net.luis.artifactory;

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
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the uploads of the web ui, the promotion of versions between repositories and the README and LICENSE of versions
 * against a server with a PostgreSQL container, skipped if docker is not available.<br>
 * <p>
 *     The archives (jars, wheels, tarballs, crates, nupkgs, Debian packages, image tarballs and module zips) are built in memory,
 *     with the files the formats read their metadata and documents from.
 * </p>
 */
@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PromotionUploadIntegrationTest {

	private static final String ADMIN_PASSWORD = "admin-password-123";
	private static final String BOB_PASSWORD = "bob-password-1234";
	private static final String OCI_MANIFEST = "application/vnd.oci.image.manifest.v1+json";

	@Container
	private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine");

	@TempDir
	static Path storage;

	private final HttpClient client = HttpClient.newHttpClient();
	private Application.Server server;
	private String base;
	private String admin;
	private String bob;

	private static String basic(String username, String password) {
		return "Basic " + Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
	}

	private static String hex(String algorithm, byte[] data) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(data));
	}

	private static byte[] utf8(String value) {
		return value.getBytes(StandardCharsets.UTF_8);
	}

	private static byte[] zip(Map<String, byte[]> entries) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (ZipOutputStream zip = new ZipOutputStream(output)) {
			for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
				zip.putNextEntry(new ZipEntry(entry.getKey()));
				zip.write(entry.getValue());
				zip.closeEntry();
			}
		}
		return output.toByteArray();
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

	private static byte[] tar(Map<String, byte[]> entries) {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		entries.forEach((name, content) -> output.writeBytes(tarEntry(name, content)));
		output.writeBytes(new byte[1024]);
		return output.toByteArray();
	}

	private static byte[] gzip(byte[] data) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(output)) {
			gzip.write(data);
		}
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

	private static byte[] deb(String name, String version, String copyright) throws IOException {
		String control = "Package: " + name + "\nVersion: " + version + "\nArchitecture: amd64\nMaintainer: Tests <tests@example.com>\nDescription: A demo\n";
		byte[] controlTar = gzip(tar(Map.of("./control", utf8(control))));
		Map<String, byte[]> data = new LinkedHashMap<>();
		data.put("./usr/bin/" + name, utf8("#!/bin/sh\n"));
		data.put("./usr/share/doc/" + name + "/copyright", utf8(copyright));
		ByteArrayOutputStream deb = new ByteArrayOutputStream();
		deb.writeBytes("!<arch>\n".getBytes(StandardCharsets.US_ASCII));
		deb.writeBytes(arMember("debian-binary", "2.0\n".getBytes(StandardCharsets.US_ASCII)));
		deb.writeBytes(arMember("control.tar.gz", controlTar));
		deb.writeBytes(arMember("data.tar.gz", gzip(tar(data))));
		return deb.toByteArray();
	}

	private static byte[] jar(String groupId, String artifactId, String version, String readme) throws IOException {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("META-INF/MANIFEST.MF", utf8("Manifest-Version: 1.0\n"));
		entries.put("META-INF/maven/" + groupId + "/" + artifactId + "/pom.properties", utf8("groupId=" + groupId + "\nartifactId=" + artifactId + "\nversion=" + version + "\n"));
		entries.put("README.md", utf8(readme));
		entries.put("META-INF/LICENSE", utf8("Apache License 2.0"));
		return zip(entries);
	}

	private static byte[] npmTarball(String name, String version, String readme) throws IOException {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		entries.put("package/package.json", utf8("{\"name\":\"" + name + "\",\"version\":\"" + version + "\",\"description\":\"A demo\"}"));
		entries.put("package/README.md", utf8(readme));
		entries.put("package/LICENSE", utf8("MIT License"));
		return gzip(tar(entries));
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
			EnvKeys.REMOTE_METADATA_TTL, "0",
			// Small, so the limits of image tarballs are reached with small test files
			EnvKeys.MAX_UPLOAD_SIZE, "1"
		)));
		this.server = Application.start(config, new DatabaseConfig(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4), MailSender.disabled());
		this.base = "http://localhost:" + this.server.port();
		this.admin = basic("admin", ADMIN_PASSWORD);
		this.bob = basic("bob", BOB_PASSWORD);
		this.expect(201, "POST", "/api/users", this.admin, "{\"username\":\"bob\",\"password\":\"" + BOB_PASSWORD + "\"}");
	}

	@AfterAll
	void stop() {
		if (this.server != null) {
			this.server.stop();
		}
	}

	private void repository(String name, String type) throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"" + name + "\",\"type\":\"" + type + "\"}");
	}

	private JsonNode documents(String repository, String packageName, String version) throws Exception {
		return Json.parse(this.expect(200, "GET", TestRepositories.path(this.client, this.base, this.admin, repository) + "/documents?package=" + URLEncoder.encode(packageName, StandardCharsets.UTF_8) + "&version=" + URLEncoder.encode(version, StandardCharsets.UTF_8), this.admin, null).body());
	}

	private JsonNode promote(int status, String source, String authorization, String body) throws Exception {
		HttpResponse<String> response = this.send("POST", TestRepositories.path(this.client, this.base, this.admin, source) + "/promote", authorization, body);
		assertEquals(status, response.statusCode(), "promote from " + source + " " + body + ": " + response.body());
		return Json.parse(response.body());
	}

	@Test
	void mavenUploadsGenerateThePomAndChecksums() throws Exception {
		this.repository("up-maven", "maven");
		byte[] jar = jar("net.example", "lib", "1.0.0", "# Lib\n\nHello from the jar");
		byte[] sources = zip(Map.of("net/example/Lib.java", utf8("class Lib {}")));
		// The coordinates come from the pom.properties of the jar, the pom is generated
		HttpResponse<String> response = this.upload("up-maven", this.admin, Map.of("extra0.classifier", "sources"), List.of(new Part("file", "lib.jar", jar), new Part("extra0", "lib-sources.jar", sources)));
		this.expect(201, response);
		JsonNode result = Json.parse(response.body());
		assertEquals("net.example:lib", result.get("packageName").asString());
		assertEquals("1.0.0", result.get("version").asString());
		assertEquals(3, result.get("paths").size());
		String pom = this.expect(200, "GET", "/maven/up-maven/net/example/lib/1.0.0/lib-1.0.0.pom", this.admin, null).body();
		assertTrue(pom.contains("<artifactId>lib</artifactId>") && pom.contains("<version>1.0.0</version>"), pom);
		assertEquals(hex("SHA-1", jar), this.expect(200, "GET", "/maven/up-maven/net/example/lib/1.0.0/lib-1.0.0.jar.sha1", this.admin, null).body());
		assertEquals(200, this.send("GET", "/maven/up-maven/net/example/lib/1.0.0/lib-1.0.0-sources.jar", this.admin, null).statusCode());
		assertTrue(this.expect(200, "GET", "/maven/up-maven/net/example/lib/maven-metadata.xml", this.admin, null).body().contains("<version>1.0.0</version>"));

		// Repeating the upload changes nothing, other content for a release is a conflict
		this.expect(200, this.upload("up-maven", this.admin, Map.of("extra0.classifier", "sources"), List.of(new Part("file", "lib.jar", jar), new Part("extra0", "lib-sources.jar", sources))));
		this.expect(409, this.upload("up-maven", this.admin, Map.of(), List.of(new Part("file", "lib.jar", jar("net.example", "lib", "1.0.0", "other")))));
		// A pom that names other coordinates is rejected, a missing coordinate is reported
		String otherPom = "<project><modelVersion>4.0.0</modelVersion><groupId>net.example</groupId><artifactId>other</artifactId><version>2.0.0</version></project>";
		this.expect(400, this.upload("up-maven", this.admin, Map.of("artifactId", "lib"), List.of(new Part("pom", "pom.xml", utf8(otherPom)))));
		this.expect(400, this.upload("up-maven", this.admin, Map.of(), List.of(new Part("file", "plain.jar", zip(Map.of("a.txt", utf8("a")))))));
		// Fields override nothing of the pom, an uploaded pom is stored as it is
		this.expect(201, this.upload("up-maven", this.admin, Map.of(), List.of(new Part("pom", "pom.xml", utf8(otherPom)))));
		assertEquals(otherPom, this.expect(200, "GET", "/maven/up-maven/net/example/other/2.0.0/other-2.0.0.pom", this.admin, null).body());

		// Snapshots get a timestamp and the next build number like a deploy of Maven
		Map<String, String> snapshot = Map.of("groupId", "net.example", "artifactId", "snap", "version", "1.1.0-SNAPSHOT");
		this.expect(201, this.upload("up-maven", this.admin, snapshot, List.of(new Part("file", "snap.jar", utf8("one")))));
		this.expect(201, this.upload("up-maven", this.admin, snapshot, List.of(new Part("file", "snap.jar", utf8("two")))));
		String metadata = this.expect(200, "GET", "/maven/up-maven/net/example/snap/1.1.0-SNAPSHOT/maven-metadata.xml", this.admin, null).body();
		assertTrue(metadata.contains("<buildNumber>2</buildNumber>"), metadata);
		assertEquals("two", this.expect(200, "GET", "/maven/up-maven/net/example/snap/1.1.0-SNAPSHOT/snap-1.1.0-SNAPSHOT.jar", this.admin, null).body());

		// The README of the jar and the license in META-INF
		JsonNode documents = this.documents("up-maven", "net.example:lib", "1.0.0");
		assertEquals("markdown", documents.get("readme").get("format").asString());
		assertTrue(documents.get("readme").get("content").asString().contains("Hello from the jar"));
		assertEquals("Apache License 2.0", documents.get("license").get("content").asString());
	}

	@Test
	void packageUploadsReadTheirMetadataFromTheFiles() throws Exception {
		// npm: the manifest is the package.json of the tarball
		this.repository("up-npm", "npm");
		byte[] tarball = npmTarball("@team/demo", "1.0.0", "# Demo\n\nThe npm README");
		this.expect(201, this.upload("up-npm", this.admin, Map.of(), List.of(new Part("file", "team-demo-1.0.0.tgz", tarball))));
		JsonNode packument = Json.parse(this.expect(200, "GET", "/npm/up-npm/@team%2fdemo", this.admin, null).body());
		assertEquals("1.0.0", packument.get("dist-tags").get("latest").asString());
		assertEquals(hex("SHA-1", tarball), packument.get("versions").get("1.0.0").get("dist").get("shasum").asString());
		assertEquals("A demo", packument.get("description").asString());
		assertArrayEquals(tarball, this.sendBytes("GET", "/npm/up-npm/@team/demo/-/demo-1.0.0.tgz", this.admin).body());
		this.expect(200, this.upload("up-npm", this.admin, Map.of(), List.of(new Part("file", "team-demo-1.0.0.tgz", tarball))));
		this.expect(409, this.upload("up-npm", this.admin, Map.of(), List.of(new Part("file", "team-demo-1.0.0.tgz", npmTarball("@team/demo", "1.0.0", "other")))));
		this.expect(201, this.upload("up-npm", this.admin, Map.of("tag", "next"), List.of(new Part("file", "team-demo-2.0.0.tgz", npmTarball("@team/demo", "2.0.0", "two")))));
		JsonNode tags = Json.parse(this.expect(200, "GET", "/npm/up-npm/-/package/@team%2fdemo/dist-tags", this.admin, null).body());
		assertEquals("1.0.0", tags.get("latest").asString());
		assertEquals("2.0.0", tags.get("next").asString());
		JsonNode npmDocuments = this.documents("up-npm", "@team/demo", "1.0.0");
		assertTrue(npmDocuments.get("readme").get("content").asString().contains("The npm README"));
		assertEquals("MIT License", npmDocuments.get("license").get("content").asString());

		// PyPI: the fields of twine are read from the METADATA of the wheel, its long description is the README
		this.repository("up-pypi", "pypi");
		String metadata = "Metadata-Version: 2.1\nName: Demo_Pkg\nVersion: 1.0\nSummary: A demo\nRequires-Python: >=3.9\nDescription-Content-Type: text/markdown\n\n# Demo\n\nThe PyPI README\n";
		byte[] wheel = zip(Map.of("demo_pkg/__init__.py", utf8(""), "demo_pkg-1.0.dist-info/METADATA", utf8(metadata), "demo_pkg-1.0.dist-info/licenses/LICENSE.txt", utf8("BSD License")));
		this.expect(201, this.upload("up-pypi", this.admin, Map.of(), List.of(new Part("file", "demo_pkg-1.0-py3-none-any.whl", wheel))));
		String page = this.expect(200, "GET", "/pypi/up-pypi/simple/demo-pkg/", this.admin, null).body();
		assertTrue(page.contains("demo_pkg-1.0-py3-none-any.whl") && page.contains("data-requires-python=\"&gt;=3.9\""), page);
		this.expect(400, this.upload("up-pypi", this.admin, Map.of(), List.of(new Part("file", "demo_pkg-2.0-py3-none-any.whl", zip(Map.of("x.py", utf8("")))))));
		JsonNode pypiDocuments = this.documents("up-pypi", "demo-pkg", "1.0");
		assertEquals("markdown", pypiDocuments.get("readme").get("format").asString());
		assertTrue(pypiDocuments.get("readme").get("content").asString().contains("The PyPI README"));
		assertEquals("BSD License", pypiDocuments.get("license").get("content").asString());

		// NuGet: the nuspec names the README, the license is an expression
		this.repository("up-nuget", "nuget");
		String nuspec = "<?xml version=\"1.0\"?><package xmlns=\"http://schemas.microsoft.com/packaging/2013/05/nuspec.xsd\"><metadata><id>Demo.Lib</id><version>1.0.0</version>"
			+ "<authors>Tests</authors><description>A demo</description><readme>docs\\README.md</readme><license type=\"expression\">MIT</license></metadata></package>";
		byte[] nupkg = zip(Map.of("Demo.Lib.nuspec", utf8(nuspec), "docs/README.md", utf8("# Demo.Lib\n\nThe NuGet README"), "lib/net8.0/Demo.Lib.dll", utf8("dll")));
		this.expect(201, this.upload("up-nuget", this.admin, Map.of(), List.of(new Part("file", "Demo.Lib.1.0.0.nupkg", nupkg))));
		assertEquals("{\"versions\":[\"1.0.0\"]}", this.expect(200, "GET", "/nuget/up-nuget/v3-flatcontainer/demo.lib/index.json", this.admin, null).body());
		this.expect(200, this.upload("up-nuget", this.admin, Map.of(), List.of(new Part("file", "Demo.Lib.1.0.0.nupkg", nupkg))));
		JsonNode nugetDocuments = this.documents("up-nuget", "demo.lib", "1.0.0");
		assertTrue(nugetDocuments.get("readme").get("content").asString().contains("The NuGet README"));
		assertEquals("MIT", nugetDocuments.get("license").get("content").asString());

		// Cargo: the index line is built from the Cargo.toml of the crate
		this.repository("up-cargo", "cargo");
		String manifest = "[package]\nedition = \"2021\"\nname = \"demo\"\nversion = \"0.1.0\"\ndescription = \"\"\"\nA demo\"\"\"\nreadme = \"README.md\"\nlicense = \"MIT\"\n\n"
			+ "[features]\ndefault = [\"std\"]\nstd = []\n\n[dependencies.serde]\nversion = \"^1.0\"\nfeatures = [\"derive\"]\noptional = true\n\n"
			+ "[dev-dependencies.tempfile]\nversion = \"3\"\n\n[target.'cfg(unix)'.dependencies]\nlibc = { version = \"0.2\", default-features = false }\n";
		byte[] crate = gzip(tar(Map.of("demo-0.1.0/Cargo.toml", utf8(manifest), "demo-0.1.0/README.md", utf8("# demo\n\nThe Cargo README"), "demo-0.1.0/src/lib.rs", utf8(""))));
		this.expect(201, this.upload("up-cargo", this.admin, Map.of(), List.of(new Part("file", "demo-0.1.0.crate", crate))));
		JsonNode line = Json.parse(this.expect(200, "GET", "/cargo/up-cargo/index/de/mo/demo", this.admin, null).body().strip());
		assertEquals("0.1.0", line.get("vers").asString());
		assertEquals(hex("SHA-256", crate), line.get("cksum").asString());
		assertEquals("[\"std\"]", Json.write(line.get("features").get("default")));
		Map<String, JsonNode> deps = new HashMap<>();
		line.get("deps").forEach(dep -> deps.put(dep.get("name").asString(), dep));
		assertEquals("^1.0", deps.get("serde").get("req").asString());
		assertTrue(deps.get("serde").get("optional").asBoolean());
		assertEquals("dev", deps.get("tempfile").get("kind").asString());
		assertEquals("cfg(unix)", deps.get("libc").get("target").asString());
		assertFalse(deps.get("libc").get("default_features").asBoolean());
		this.expect(200, this.upload("up-cargo", this.admin, Map.of(), List.of(new Part("file", "demo-0.1.0.crate", crate))));
		assertTrue(this.documents("up-cargo", "demo", "0.1.0").get("readme").get("content").asString().contains("The Cargo README"));

		// Debian: the copyright of the package is its license
		this.repository("up-debian", "debian");
		this.expect(400, this.upload("up-debian", this.admin, Map.of(), List.of(new Part("file", "demo.deb", deb("demo", "1.0", "Copyright demo")))));
		this.expect(201, this.upload("up-debian", this.admin, Map.of("distribution", "stable", "component", "main"), List.of(new Part("file", "demo_1.0_amd64.deb", deb("demo", "1.0", "Copyright 2026 Tests")))));
		assertTrue(this.expect(200, "GET", "/debian/up-debian/dists/stable/main/binary-amd64/Packages", this.admin, null).body().contains("Package: demo"));
		assertEquals("Copyright 2026 Tests", this.documents("up-debian", "demo", "1.0").get("license").get("content").asString());

		// Go: the fields name the module and the version, the go.mod is taken from the zip
		this.repository("up-go", "go");
		byte[] module = zip(Map.of("example.com/demo@v1.0.0/go.mod", utf8("module example.com/demo\n"), "example.com/demo@v1.0.0/README.md", utf8("# demo\n\nThe Go README")));
		this.expect(201, this.upload("up-go", this.admin, Map.of("module", "example.com/demo", "version", "v1.0.0"), List.of(new Part("zip", "demo.zip", module))));
		assertEquals("v1.0.0\n", this.expect(200, "GET", "/go/up-go/example.com/demo/@v/list", this.admin, null).body());
		this.expect(400, this.upload("up-go", this.admin, Map.of("module", "example.com/other", "version", "v1.0.0"), List.of(new Part("zip", "demo.zip", module))));
		assertTrue(this.documents("up-go", "example.com/demo", "v1.0.0").get("readme").get("content").asString().contains("The Go README"));
	}

	@Test
	void imageTarballsAreImported() throws Exception {
		this.repository("up-oci", "oci");
		// The older layout of docker save, the manifest is generated
		byte[] config = utf8("{\"architecture\":\"amd64\",\"os\":\"linux\",\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[]}}");
		byte[] layer = tar(Map.of("hello.txt", utf8("hello")));
		Map<String, byte[]> legacy = new LinkedHashMap<>();
		legacy.put("manifest.json", utf8("[{\"Config\":\"config.json\",\"RepoTags\":[\"demo:1.0\"],\"Layers\":[\"abc/layer.tar\"]}]"));
		legacy.put("config.json", config);
		legacy.put("abc/layer.tar", layer);
		JsonNode result = Json.parse(this.expect(201, this.upload("up-oci", this.admin, Map.of("image", "team/demo"), List.of(new Part("file", "demo.tar", tar(legacy))))).body());
		String digest = result.get("version").asString();
		HttpResponse<byte[]> pulled = this.sendBytes("GET", "/v2/up-oci/team/demo/manifests/1.0", Map.of("Authorization", this.admin, "Accept", OCI_MANIFEST));
		assertEquals(digest, pulled.headers().firstValue("Docker-Content-Digest").orElse(null), "the tag of the tarball");
		assertArrayEquals(layer, this.sendBytes("GET", "/v2/up-oci/team/demo/blobs/sha256:" + hex("SHA-256", layer), Map.of("Authorization", this.admin)).body());

		// An OCI image layout with the tags of the request
		byte[] layoutConfig = utf8("{\"architecture\":\"arm64\",\"os\":\"linux\"}");
		byte[] layoutLayer = gzip(tar(Map.of("world.txt", utf8("world"))));
		byte[] manifest = utf8("{\"schemaVersion\":2,\"mediaType\":\"" + OCI_MANIFEST + "\",\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"digest\":\"sha256:" + hex("SHA-256", layoutConfig)
			+ "\",\"size\":" + layoutConfig.length + "},\"layers\":[{\"mediaType\":\"application/vnd.oci.image.layer.v1.tar+gzip\",\"digest\":\"sha256:" + hex("SHA-256", layoutLayer) + "\",\"size\":" + layoutLayer.length + "}]}");
		Map<String, byte[]> layout = new LinkedHashMap<>();
		layout.put("oci-layout", utf8("{\"imageLayoutVersion\":\"1.0.0\"}"));
		layout.put("index.json", utf8("{\"schemaVersion\":2,\"manifests\":[{\"mediaType\":\"" + OCI_MANIFEST + "\",\"digest\":\"sha256:" + hex("SHA-256", manifest) + "\",\"size\":" + manifest.length + "}]}"));
		layout.put("blobs/sha256/" + hex("SHA-256", manifest), manifest);
		layout.put("blobs/sha256/" + hex("SHA-256", layoutConfig), layoutConfig);
		layout.put("blobs/sha256/" + hex("SHA-256", layoutLayer), layoutLayer);
		this.expect(201, this.upload("up-oci", this.admin, Map.of("image", "team/layout", "tags", "latest, 2.0"), List.of(new Part("file", "layout.tar", tar(layout)))));
		assertArrayEquals(manifest, this.sendBytes("GET", "/v2/up-oci/team/layout/manifests/2.0", Map.of("Authorization", this.admin, "Accept", OCI_MANIFEST)).body());
		this.expect(200, this.upload("up-oci", this.admin, Map.of("image", "team/layout", "tags", "latest"), List.of(new Part("file", "layout.tar", tar(layout)))));
		// The tag of another image is not moved in a repository without redeploys
		this.expect(409, this.upload("up-oci", this.admin, Map.of("image", "team/layout", "tags", "latest"), List.of(new Part("file", "demo.tar", tar(legacy)))));
		// unless the tag matches a mutable tag pattern of the repository
		this.expect(200, this.send("PATCH", "/api/repositories/oci/up-oci", this.admin, "{\"mutableTags\":[\"lat*\"]}"));
		this.expect(201, this.upload("up-oci", this.admin, Map.of("image", "team/layout", "tags", "latest"), List.of(new Part("file", "demo.tar", tar(legacy)))));
		this.expect(409, this.upload("up-oci", this.admin, Map.of("image", "team/layout", "tags", "2.0"), List.of(new Part("file", "demo.tar", tar(legacy)))));
		this.expect(400, this.upload("up-oci", this.admin, Map.of("image", "team/broken"), List.of(new Part("file", "broken.tar", tar(Map.of("readme.txt", utf8("no image")))))));

		// One transaction: a tarball whose tag can not be moved leaves neither its manifest nor its version behind
		byte[] otherConfig = utf8("{\"architecture\":\"amd64\",\"os\":\"linux\",\"rootfs\":{\"type\":\"layers\",\"diff_ids\":[]},\"other\":true}");
		Map<String, byte[]> other = new LinkedHashMap<>();
		other.put("manifest.json", utf8("[{\"Config\":\"config.json\",\"Layers\":[\"layer.tar\"]}]"));
		other.put("config.json", otherConfig);
		other.put("layer.tar", tar(Map.of("other.txt", utf8("other"))));
		HttpResponse<String> refused = this.upload("up-oci", this.admin, Map.of("image", "team/layout", "tags", "2.0"), List.of(new Part("file", "other.tar", tar(other))));
		this.expect(409, refused);
		JsonNode versions = Json.parse(this.expect(200, "GET", "/api/repositories/oci/up-oci/packages/team/layout", this.admin, null).body()).get("versions");
		assertEquals(2, versions.size(), "only the versions of the earlier imports: " + versions);
		for (JsonNode version : versions) {
			String recorded = version.get("version").asString();
			assertEquals(200, this.sendBytes("GET", "/v2/up-oci/team/layout/manifests/" + recorded, Map.of("Authorization", this.admin, "Accept", OCI_MANIFEST)).statusCode());
		}
	}

	@Test
	void imageTarballsAreLimitedByTheirDecompressedSizeAndTheQuota() throws Exception {
		this.repository("up-oci-limits", "oci");
		// A gzip tarball of a few kilobytes that expands beyond twice the maximum upload size (1 MB in this test), every entry alone is below it
		Map<String, byte[]> bomb = new LinkedHashMap<>();
		for (int i = 0; i < 5; i++) {
			bomb.put("zeros-" + i + ".bin", new byte[600 * 1024]);
		}
		byte[] compressed = gzip(tar(bomb));
		assertTrue(compressed.length < 64 * 1024, compressed.length + " bytes");
		HttpResponse<String> expanded = this.upload("up-oci-limits", this.admin, Map.of("image", "team/bomb"), List.of(new Part("file", "bomb.tar.gz", compressed)));
		this.expect(413, expanded);
		assertTrue(expanded.body().contains("decompressed"), expanded.body());

		// The quota is checked against the running total while the tarball is read, not once every entry was stored.
		// The compressed tarball itself fits the quota, its entries do not, and it is no image, so without the check it would fail as such
		this.expect(200, "PATCH", "/api/repositories/oci/up-oci-limits/settings", this.admin, "{\"storage.max-size\":10000}");
		Map<String, byte[]> large = new LinkedHashMap<>();
		for (int i = 0; i < 2; i++) {
			byte[] content = new byte[6000];
			Arrays.fill(content, (byte) (i + 1));
			large.put("part-" + i + ".bin", content);
		}
		byte[] small = gzip(tar(large));
		assertTrue(small.length < 10000, small.length + " bytes");
		this.expect(507, this.upload("up-oci-limits", this.admin, Map.of("image", "team/large"), List.of(new Part("file", "large.tar.gz", small))));
	}

	@Test
	void uploadsRespectAccessQuotasAndClasses() throws Exception {
		this.repository("up-generic", "generic");
		this.expect(201, this.upload("up-generic", this.admin, Map.of("path", "/docs/guide/README.md"), List.of(new Part("file", "README.md", utf8("# Guide\n\nThe folder README")))));
		assertEquals("# Guide\n\nThe folder README", this.expect(200, "GET", "/generic/up-generic/docs/guide/README.md", this.admin, null).body());
		JsonNode folder = Json.parse(this.expect(200, "GET", "/api/repositories/generic/up-generic/documents?path=docs/guide/", this.admin, null).body());
		assertEquals("README.md", folder.get("readme").get("name").asString());
		assertTrue(folder.get("license").isNull());
		this.expect(400, this.upload("up-generic", this.admin, Map.of("path", "docs/../secret"), List.of(new Part("file", "secret", utf8("x")))));

		// A reader can not upload, a writer restricted to a pattern only below it
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"up-generic\",\"username\":\"bob\",\"level\":\"READ\"}");
		this.expect(403, this.upload("up-generic", this.bob, Map.of("path", "bob/file.txt"), List.of(new Part("file", "file.txt", utf8("x")))));
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"up-generic\",\"username\":\"bob\",\"pattern\":\"bob/**\",\"level\":\"WRITE\"}");
		this.expect(201, this.upload("up-generic", this.bob, Map.of("path", "bob/file.txt"), List.of(new Part("file", "file.txt", utf8("x")))));
		this.expect(403, this.upload("up-generic", this.bob, Map.of("path", "other/file.txt"), List.of(new Part("file", "file.txt", utf8("x")))));

		// The storage quota and the class of the repository
		this.repository("up-quota", "generic");
		this.expect(200, "PATCH", "/api/repositories/generic/up-quota/settings", this.admin, "{\"storage.max-size\":10000}");
		this.expect(507, this.upload("up-quota", this.admin, Map.of("path", "big.bin"), List.of(new Part("file", "big.bin", new byte[20000]))));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"up-virtual\",\"type\":\"generic\",\"members\":[\"up-generic\"]}");
		this.expect(405, this.upload("up-virtual", this.admin, Map.of("path", "a.txt"), List.of(new Part("file", "a.txt", utf8("a")))));
		assertEquals(400, this.send("POST", "/api/repositories/generic/up-generic/upload", this.admin, "{}").statusCode(), "a json body");
	}

	@Test
	void versionsAreCopiedAndMoved() throws Exception {
		// npm: a copy keeps the source, latest only moves forward
		this.repository("npm-staging", "npm");
		this.repository("npm-release", "npm");
		this.expect(201, this.upload("npm-staging", this.admin, Map.of(), List.of(new Part("file", "a.tgz", npmTarball("lib", "1.0.0", "one")))));
		this.expect(201, this.upload("npm-staging", this.admin, Map.of("tag", "beta"), List.of(new Part("file", "b.tgz", npmTarball("lib", "2.0.0-beta.1", "beta")))));
		JsonNode copied = this.promote(200, "npm-staging", this.admin, "{\"target\":\"npm-release\",\"packageName\":\"lib\",\"version\":\"1.0.0\"}");
		assertTrue(copied.get("changed").asBoolean());
		assertEquals(1, copied.get("files").asInt());
		JsonNode packument = Json.parse(this.expect(200, "GET", "/npm/npm-release/lib", this.admin, null).body());
		assertEquals("1.0.0", packument.get("dist-tags").get("latest").asString());
		assertEquals(this.base + "/npm/npm-release/lib/-/lib-1.0.0.tgz", packument.get("versions").get("1.0.0").get("dist").get("tarball").asString());
		assertArrayEquals(npmTarball("lib", "1.0.0", "one"), this.sendBytes("GET", "/npm/npm-release/lib/-/lib-1.0.0.tgz", this.admin).body());
		assertFalse(this.promote(200, "npm-staging", this.admin, "{\"target\":\"npm-release\",\"packageName\":\"lib\",\"version\":\"1.0.0\"}").get("changed").asBoolean(), "promoting again changes nothing");
		this.promote(200, "npm-staging", this.admin, "{\"target\":\"npm-release\",\"packageName\":\"lib\",\"versions\":[\"2.0.0-beta.1\"]}");
		JsonNode tags = Json.parse(this.expect(200, "GET", "/npm/npm-release/-/package/lib/dist-tags", this.admin, null).body());
		assertEquals("1.0.0", tags.get("latest").asString(), "a pre-release does not become latest");
		assertEquals("2.0.0-beta.1", tags.get("beta").asString(), "the tags of the source are promoted");
		assertEquals(2, Json.parse(this.expect(200, "GET", "/api/repositories/npm/npm-staging/packages/lib", this.admin, null).body()).get("versions").size(), "a copy keeps the source");
		assertTrue(this.documents("npm-release", "lib", "1.0.0").get("readme").get("content").asString().contains("one"));

		// Maven: a move deletes the version from the source, the target generates the checksums and the metadata
		this.repository("maven-staging", "maven");
		this.repository("maven-release", "maven");
		byte[] jar = jar("net.example", "app", "1.0.0", "app");
		this.expect(201, this.upload("maven-staging", this.admin, Map.of(), List.of(new Part("file", "app.jar", jar))));
		JsonNode moved = this.promote(200, "maven-staging", this.admin, "{\"target\":\"maven-release\",\"mode\":\"move\",\"packageName\":\"net.example:app\",\"version\":\"1.0.0\"}");
		assertEquals("move", moved.get("mode").asString());
		assertEquals(2, moved.get("files").asInt(), "the jar and the pom");
		assertEquals(hex("SHA-1", jar), this.expect(200, "GET", "/maven/maven-release/net/example/app/1.0.0/app-1.0.0.jar.sha1", this.admin, null).body());
		assertTrue(this.expect(200, "GET", "/maven/maven-release/net/example/app/maven-metadata.xml", this.admin, null).body().contains("<version>1.0.0</version>"));
		assertEquals(404, this.send("GET", "/api/repositories/maven/maven-staging/packages/net.example:app", this.admin, null).statusCode(), "the version left the source");
		assertEquals(404, this.send("GET", "/maven/maven-staging/net/example/app/1.0.0/app-1.0.0.jar", this.admin, null).statusCode());
		JsonNode audit = Json.parse(this.expect(200, "GET", "/api/audit?action=package.promote&repository=maven-release", this.admin, null).body());
		assertEquals("net.example:app@1.0.0", audit.get(0).get("target").asString());
		assertEquals("moved from maven/maven-staging", audit.get(0).get("detail").asString());

		// An immutable target rejects other content for a version it has, nothing of the promotion is stored
		this.expect(201, this.upload("maven-staging", this.admin, Map.of(), List.of(new Part("file", "app.jar", jar("net.example", "app", "1.0.0", "other")))));
		this.promote(409, "maven-staging", this.admin, "{\"target\":\"maven-release\",\"packageName\":\"net.example:app\",\"version\":\"1.0.0\"}");
		assertEquals(hex("SHA-1", jar), this.expect(200, "GET", "/maven/maven-release/net/example/app/1.0.0/app-1.0.0.jar.sha1", this.admin, null).body());
		this.promote(404, "maven-staging", this.admin, "{\"target\":\"maven-release\",\"packageName\":\"net.example:app\",\"version\":\"9.9.9\"}");
		this.promote(400, "maven-staging", this.admin, "{\"target\":\"npm/npm-release\",\"packageName\":\"net.example:app\",\"version\":\"1.0.0\"}");
		this.promote(400, "maven-staging", this.admin, "{\"target\":\"maven-staging\",\"packageName\":\"net.example:app\",\"version\":\"1.0.0\"}");
		this.promote(404, "maven-staging", this.admin, "{\"target\":\"missing\",\"packageName\":\"net.example:app\",\"version\":\"1.0.0\"}");

		// Generic: a folder is promoted to another path
		this.repository("generic-staging", "generic");
		this.repository("generic-release", "generic");
		this.expect(201, this.upload("generic-staging", this.admin, Map.of("path", "build/42/app.bin"), List.of(new Part("file", "app.bin", utf8("binary")))));
		this.expect(201, this.upload("generic-staging", this.admin, Map.of("path", "build/42/notes.txt"), List.of(new Part("file", "notes.txt", utf8("notes")))));
		JsonNode folder = this.promote(200, "generic-staging", this.admin, "{\"target\":\"generic-release\",\"path\":\"build/42\",\"targetPath\":\"releases/1.0\"}");
		assertEquals(2, folder.get("files").asInt());
		assertEquals("binary", this.expect(200, "GET", "/generic/generic-release/releases/1.0/app.bin", this.admin, null).body());
		assertEquals("notes", this.expect(200, "GET", "/generic/generic-release/releases/1.0/notes.txt", this.admin, null).body());
		this.promote(400, "generic-staging", this.admin, "{\"target\":\"generic-release\"}");

		// Debian: the packages move into another distribution of the target
		this.repository("debian-staging", "debian");
		this.repository("debian-release", "debian");
		this.expect(201, this.upload("debian-staging", this.admin, Map.of("distribution", "unstable"), List.of(new Part("file", "tool.deb", deb("tool", "2.0", "Copyright tool")))));
		this.promote(200, "debian-staging", this.admin, "{\"target\":\"debian-release\",\"packageName\":\"tool\",\"version\":\"2.0\",\"distribution\":\"stable\"}");
		String packages = this.expect(200, "GET", "/debian/debian-release/dists/stable/main/binary-amd64/Packages", this.admin, null).body();
		assertTrue(packages.contains("Package: tool") && packages.contains("Filename: pool/stable/main/t/tool/tool_2.0_amd64.deb"), packages);

		// Cargo, PyPI, NuGet and Go keep their indexes and files in the target
		this.repository("cargo-staging", "cargo");
		this.repository("cargo-release", "cargo");
		byte[] crate = gzip(tar(Map.of("tiny-1.0.0/Cargo.toml", utf8("[package]\nname = \"tiny\"\nversion = \"1.0.0\"\n"))));
		this.expect(201, this.upload("cargo-staging", this.admin, Map.of(), List.of(new Part("file", "tiny-1.0.0.crate", crate))));
		this.promote(200, "cargo-staging", this.admin, "{\"target\":\"cargo-release\",\"packageName\":\"tiny\",\"version\":\"1.0.0\"}");
		assertEquals(hex("SHA-256", crate), Json.parse(this.expect(200, "GET", "/cargo/cargo-release/index/ti/ny/tiny", this.admin, null).body().strip()).get("cksum").asString());

		this.repository("go-staging", "go");
		this.repository("go-release", "go");
		byte[] module = zip(Map.of("example.com/tool@v1.2.0/go.mod", utf8("module example.com/tool\n")));
		this.expect(201, this.upload("go-staging", this.admin, Map.of("module", "example.com/tool", "version", "v1.2.0"), List.of(new Part("zip", "tool.zip", module))));
		this.promote(200, "go-staging", this.admin, "{\"target\":\"go-release\",\"packageName\":\"example.com/tool\",\"version\":\"v1.2.0\"}");
		assertEquals("v1.2.0\n", this.expect(200, "GET", "/go/go-release/example.com/tool/@v/list", this.admin, null).body());
		assertEquals("module example.com/tool\n", this.expect(200, "GET", "/go/go-release/example.com/tool/@v/v1.2.0.mod", this.admin, null).body());
	}

	@Test
	void imagesArePromotedWithTheirBlobsAndTags() throws Exception {
		this.repository("oci-staging", "oci");
		this.repository("oci-release", "oci");
		List<String> tagged = new java.util.concurrent.CopyOnWriteArrayList<>();
		this.server.services().webhooks().onEvent(event -> {
			if ("package.tagged".equals(event.type())) {
				tagged.add(event.repository() + "/" + event.target() + "@" + event.values().get("digest").asString());
			}
		});
		byte[] config = utf8("{\"architecture\":\"amd64\",\"os\":\"linux\"}");
		byte[] layer = tar(Map.of("app.txt", utf8("app")));
		Map<String, byte[]> legacy = new LinkedHashMap<>();
		legacy.put("manifest.json", utf8("[{\"Config\":\"config.json\",\"RepoTags\":[\"app:3.0\"],\"Layers\":[\"l/layer.tar\"]}]"));
		legacy.put("config.json", config);
		legacy.put("l/layer.tar", layer);
		String digest = Json.parse(this.expect(201, this.upload("oci-staging", this.admin, Map.of("image", "team/app"), List.of(new Part("file", "app.tar", tar(legacy))))).body()).get("version").asString();
		// The version may be given as a tag of the source
		this.promote(200, "oci-staging", this.admin, "{\"target\":\"oci-release\",\"packageName\":\"team/app\",\"version\":\"3.0\"}");
		HttpResponse<byte[]> pulled = this.sendBytes("GET", "/v2/oci-release/team/app/manifests/3.0", Map.of("Authorization", this.admin, "Accept", OCI_MANIFEST));
		assertEquals(List.of("oci-staging/team/app:3.0@" + digest, "oci-release/team/app:3.0@" + digest), List.copyOf(tagged), "the import and the promotion set the tag");
		assertEquals(digest, pulled.headers().firstValue("Docker-Content-Digest").orElse(null));
		assertArrayEquals(layer, this.sendBytes("GET", "/v2/oci-release/team/app/blobs/sha256:" + hex("SHA-256", layer), Map.of("Authorization", this.admin)).body());
		assertArrayEquals(config, this.sendBytes("GET", "/v2/oci-release/team/app/blobs/sha256:" + hex("SHA-256", config), Map.of("Authorization", this.admin)).body());
	}

	@Test
	void promotionsRequireTheLevelsOnBothRepositories() throws Exception {
		this.repository("perm-staging", "npm");
		this.repository("perm-release", "npm");
		this.expect(201, this.upload("perm-staging", this.admin, Map.of(), List.of(new Part("file", "a.tgz", npmTarball("perm", "1.0.0", "perm")))));
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"perm-staging\",\"username\":\"bob\",\"level\":\"READ\"}");
		this.promote(404, "perm-staging", this.bob, "{\"target\":\"perm-release\",\"packageName\":\"perm\",\"version\":\"1.0.0\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"perm-release\",\"username\":\"bob\",\"level\":\"READ\"}");
		this.promote(403, "perm-staging", this.bob, "{\"target\":\"perm-release\",\"packageName\":\"perm\",\"version\":\"1.0.0\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"perm-release\",\"username\":\"bob\",\"pattern\":\"other-*\",\"level\":\"WRITE\"}");
		this.promote(403, "perm-staging", this.bob, "{\"target\":\"perm-release\",\"packageName\":\"perm\",\"version\":\"1.0.0\"}");
		this.expect(200, "PUT", "/api/permissions", this.admin, "{\"repository\":\"perm-release\",\"username\":\"bob\",\"level\":\"WRITE\"}");
		this.promote(403, "perm-staging", this.bob, "{\"target\":\"perm-release\",\"mode\":\"move\",\"packageName\":\"perm\",\"version\":\"1.0.0\"}");
		this.promote(200, "perm-staging", this.bob, "{\"target\":\"perm-release\",\"packageName\":\"perm\",\"version\":\"1.0.0\"}");
		assertEquals(401, this.send("POST", "/api/repositories/npm/perm-staging/promote", null, "{\"target\":\"perm-release\",\"packageName\":\"perm\",\"version\":\"1.0.0\"}").statusCode());

		// The quota of the target applies, a promotion that does not fit is rejected
		this.repository("perm-quota", "npm");
		this.expect(200, "PATCH", "/api/repositories/npm/perm-quota/settings", this.admin, "{\"storage.max-size\":10}");
		this.promote(507, "perm-staging", this.admin, "{\"target\":\"perm-quota\",\"packageName\":\"perm\",\"version\":\"1.0.0\"}");
	}

	@Test
	void cachedVersionsOfRemoteRepositoriesAreCopied() throws Exception {
		this.repository("remote-up", "npm");
		this.repository("remote-release", "npm");
		this.expect(201, this.upload("remote-up", this.admin, Map.of(), List.of(new Part("file", "a.tgz", npmTarball("cached", "1.0.0", "cached")))));
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"remote-npm\",\"type\":\"npm\",\"remote\":{\"url\":\"" + this.base + "/npm/remote-up\",\"cacheEnabled\":true,\"username\":\"admin\",\"password\":\"" + ADMIN_PASSWORD + "\"}}");
		this.expect(200, "GET", "/npm/remote-npm/cached", this.admin, null);
		this.promote(404, "remote-npm", this.admin, "{\"target\":\"remote-release\",\"packageName\":\"cached\",\"version\":\"1.0.0\"}");
		// The tarball is cached once it was downloaded through the remote repository
		this.sendBytes("GET", "/npm/remote-npm/cached/-/cached-1.0.0.tgz", Map.of("Authorization", this.admin));
		this.promote(400, "remote-npm", this.admin, "{\"target\":\"remote-release\",\"mode\":\"move\",\"packageName\":\"cached\",\"version\":\"1.0.0\"}");
		this.promote(200, "remote-npm", this.admin, "{\"target\":\"remote-release\",\"packageName\":\"cached\",\"version\":\"1.0.0\"}");
		assertArrayEquals(npmTarball("cached", "1.0.0", "cached"), this.sendBytes("GET", "/npm/remote-release/cached/-/cached-1.0.0.tgz", this.admin).body());
		this.promote(400, "remote-release", this.admin, "{\"target\":\"remote-npm\",\"packageName\":\"cached\",\"version\":\"1.0.0\"}");
	}

	@Test
	void documentsFollowTheFilesOfAVersion() throws Exception {
		this.expect(201, "POST", "/api/repositories", this.admin, "{\"name\":\"doc-maven\",\"type\":\"maven\",\"allowRedeploy\":true}");
		this.expect(201, this.upload("doc-maven", this.admin, Map.of(), List.of(new Part("file", "doc.jar", jar("net.example", "doc", "1.0", "first")))));
		assertEquals("first", this.documents("doc-maven", "net.example:doc", "1.0").get("readme").get("content").asString());
		// A redeploy changes the files of the version, the documents are extracted again
		this.expect(201, this.upload("doc-maven", this.admin, Map.of(), List.of(new Part("file", "doc.jar", jar("net.example", "doc", "1.0", "second")))));
		assertEquals("second", this.documents("doc-maven", "net.example:doc", "1.0").get("readme").get("content").asString());
		// A version without documents
		this.expect(201, this.upload("doc-maven", this.admin, Map.of("groupId", "net.example", "artifactId", "empty", "version", "1.0"), List.of(new Part("file", "empty.jar", zip(Map.of("a.class", utf8("x")))))));
		JsonNode empty = this.documents("doc-maven", "net.example:empty", "1.0");
		assertTrue(empty.get("readme").isNull() && empty.get("license").isNull());
		assertEquals(404, this.send("GET", "/api/repositories/maven/doc-maven/documents?package=net.example:doc&version=9", this.admin, null).statusCode());
		assertEquals(400, this.send("GET", "/api/repositories/maven/doc-maven/documents?package=net.example:doc", this.admin, null).statusCode());
	}

	//region Requests
	private record Part(String name, String fileName, byte[] content) {}

	private HttpResponse<String> upload(String repository, String authorization, Map<String, String> fields, List<Part> files) throws IOException, InterruptedException {
		String boundary = "----lartifactory" + UUID.randomUUID();
		ByteArrayOutputStream body = new ByteArrayOutputStream();
		for (Map.Entry<String, String> field : fields.entrySet()) {
			body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field.getKey() + "\"\r\n\r\n" + field.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
		}
		for (Part file : files) {
			body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + file.name() + "\"; filename=\"" + file.fileName() + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
			body.writeBytes(file.content());
			body.writeBytes("\r\n".getBytes(StandardCharsets.UTF_8));
		}
		body.writeBytes(("--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
		HttpRequest request = HttpRequest.newBuilder(URI.create(this.base + TestRepositories.path(this.client, this.base, this.admin, repository) + "/upload"))
			.POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).header("Authorization", authorization).header("Content-Type", "multipart/form-data; boundary=" + boundary).build();
		return this.client.send(request, HttpResponse.BodyHandlers.ofString());
	}

	private HttpResponse<String> expect(int status, HttpResponse<String> response) {
		assertEquals(status, response.statusCode(), response.request().method() + " " + response.request().uri() + ": " + response.body());
		return response;
	}

	private HttpResponse<String> expect(int status, String method, String path, String authorization, String body) throws IOException, InterruptedException {
		HttpResponse<String> response = this.send(method, path, authorization, body);
		assertEquals(status, response.statusCode(), method + " " + path + ": " + response.body());
		return response;
	}

	private HttpResponse<byte[]> sendBytes(String method, String path, String authorization) throws IOException, InterruptedException {
		return this.sendBytes(method, path, Map.of("Authorization", authorization));
	}

	private HttpResponse<byte[]> sendBytes(String method, String path, Map<String, String> headers) throws IOException, InterruptedException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(this.base + path)).method(method, HttpRequest.BodyPublishers.noBody());
		headers.forEach(builder::header);
		HttpResponse<byte[]> response = this.client.send(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
		assertEquals(200, response.statusCode(), method + " " + path + ": " + new String(response.body(), StandardCharsets.UTF_8));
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
	//endregion
}
