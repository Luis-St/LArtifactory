package net.luis.artifactory.handler.format;

import net.luis.artifactory.database.entity.RemoteConfigEntity;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the parsing of upstream registries and apt repositories by the remote and virtual repositories of OCI and Debian.<br>
 */
class OciDebianFormatTest {
	
	private static RemoteConfigEntity remote(String url) {
		return new RemoteConfigEntity("remote", url, true, null, null, null);
	}
	
	@Test
	void dockerHubOfficialImagesGetTheLibraryPrefix() {
		assertEquals("library/nginx", OciUpstream.upstreamName(remote("https://registry-1.docker.io"), "nginx"));
		assertEquals("library/nginx", OciUpstream.upstreamName(remote("https://index.docker.io"), "nginx"));
		assertEquals("bitnami/nginx", OciUpstream.upstreamName(remote("https://registry-1.docker.io"), "bitnami/nginx"), "a nested name is kept");
		assertEquals("nginx", OciUpstream.upstreamName(remote("https://ghcr.io"), "nginx"), "another registry has no official images");
	}
	
	@Test
	void bearerChallengesAreParsed() {
		Map<String, String> challenge = OciUpstream.parseChallenge("Bearer realm=\"https://auth.docker.io/token\",service=\"registry.docker.io\",scope=\"repository:library/nginx:pull,push\"");
		assertEquals("bearer", challenge.get(""));
		assertEquals("https://auth.docker.io/token", challenge.get("realm"));
		assertEquals("registry.docker.io", challenge.get("service"));
		assertEquals("repository:library/nginx:pull,push", challenge.get("scope"), "a comma inside a quoted value");
		Map<String, String> unquoted = OciUpstream.parseChallenge("Basic realm=registry, charset=\"UTF-8\"");
		assertEquals("basic", unquoted.get(""));
		assertEquals("registry", unquoted.get("realm"));
		assertEquals("UTF-8", unquoted.get("charset"));
	}
	
	@Test
	void linkHeadersAndAcceptHeaders() {
		assertEquals("n=100&last=b", OciHandler.nextQuery("</v2/library/nginx/tags/list?n=100&last=b>; rel=\"next\""));
		assertNull(OciHandler.nextQuery("</v2/a/tags/list?n=1>; rel=\"prev\""));
		assertNull(OciHandler.nextQuery(null));
		assertTrue(OciHandler.accepts(null, OciHandler.OCI_MANIFEST));
		assertTrue(OciHandler.accepts("application/vnd.oci.image.index.v1+json, application/vnd.oci.image.manifest.v1+json;q=0.5", OciHandler.OCI_MANIFEST));
		assertFalse(OciHandler.accepts(OciHandler.DOCKER_MANIFEST, OciHandler.OCI_INDEX));
		assertTrue(OciHandler.accepts("*/*", OciHandler.OCI_INDEX));
	}
	
	@Test
	void releaseFilesAreParsed() {
		String text = "Origin: Debian\nSuite: stable\nArchitectures: amd64 arm64\nComponents: main contrib\nAcquire-By-Hash: yes\nMD5Sum:\n 0123 10 main/binary-amd64/Packages\n"
			+ "SHA256:\n " + "a".repeat(64) + " 10 main/binary-amd64/Packages\n " + "b".repeat(64) + " 4 main/binary-amd64/Packages.xz\n " + "c".repeat(64) + " 7 main/i18n/Translation-en\n"
			+ "SHA512:\n " + "d".repeat(128) + " 10 main/binary-amd64/Packages\n";
		DebianIndex.Release release = DebianIndex.parseRelease(text);
		assertTrue(release.acquireByHash());
		assertEquals(List.of("main", "contrib"), release.components());
		assertEquals(List.of("amd64", "arm64"), release.architectures());
		assertEquals(3, release.entries().size(), "the md5 section is ignored");
		DebianIndex.Entry packages = release.entries().get("main/binary-amd64/Packages");
		assertEquals(10, packages.size());
		assertEquals("a".repeat(64), packages.sha256());
		assertEquals("d".repeat(128), packages.sha512());
		assertEquals("main/binary-amd64", packages.directory());
		assertEquals(packages, release.byHash("main/binary-amd64", "SHA512", "d".repeat(128)));
		assertNull(release.byHash("main/binary-arm64", "SHA256", "a".repeat(64)), "a hash of another directory");
		assertEquals("main/binary-amd64/Packages.xz", release.packages("main", "amd64").path(), "the smallest compression");
		assertNull(release.packages("contrib", "amd64"));
	}
	
	@Test
	void packagesParagraphsAndFields() throws Exception {
		String index = "Package: a\nVersion: 1.0\nDescription: first\n line\n\n\nPackage: b\nVersion: 2.0\n";
		ByteArrayOutputStream gzipped = new ByteArrayOutputStream();
		try (GZIPOutputStream gzip = new GZIPOutputStream(gzipped)) {
			gzip.write(index.getBytes(StandardCharsets.UTF_8));
		}
		List<String> paragraphs = new ArrayList<>();
		DebianIndex.paragraphs(DebianIndex.decompress("Packages.gz", new ByteArrayInputStream(gzipped.toByteArray())), paragraphs::add);
		assertEquals(List.of("Package: a\nVersion: 1.0\nDescription: first\n line\n", "Package: b\nVersion: 2.0\n"), paragraphs);
		assertEquals("1.0", DebianIndex.field(paragraphs.getFirst(), "Version"));
		assertEquals("first", DebianIndex.field(paragraphs.getFirst(), "description"));
		assertNull(DebianIndex.field(paragraphs.getFirst(), "Vers"));
		assertThrows(java.io.IOException.class, () -> DebianIndex.decompress("Packages.bz2", new ByteArrayInputStream(new byte[0])));
	}
	
	@Test
	void poolFileNames() {
		assertEquals("amd64", DebianRemote.architecture("nginx_1.22.1-9_amd64.deb"));
		assertEquals("all", DebianRemote.architecture("libc-l10n_2.36-9_all.deb"));
		assertNull(DebianRemote.architecture("README"));
		assertEquals("nginx", DebianRemote.packageName("pool/main/n/nginx/nginx_1.22.1-9_amd64.deb"));
		assertEquals("README", DebianRemote.packageName("pool/README"));
	}
}
