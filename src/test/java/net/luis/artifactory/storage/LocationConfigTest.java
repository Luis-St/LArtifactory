package net.luis.artifactory.storage;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class LocationConfigTest {
	
	private static final String FINGERPRINT = "SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8";
	
	private static SftpLocationConfig.Builder sftp() {
		return SftpLocationConfig.builder().host("u123.your-storagebox.de").port(23).username("u123-sub1").privateKeyPath("/run/secrets/storage_key").hostKeyFingerprint(FINGERPRINT);
	}
	
	@Test
	void localPathFollowsTheStoragePathUntilItIsSet() {
		LocalLocationConfig config = LocalLocationConfig.builder().path("").build();
		assertNull(config.path());
		assertEquals(Path.of("/data"), config.effectivePath(Path.of("/data")));
		assertEquals("{}", config.toJson().toString());
		LocalLocationConfig set = LocalLocationConfig.builder().path("/mnt/share/").build();
		assertEquals(Path.of("/mnt/share"), set.effectivePath(Path.of("/data")));
		assertEquals(set, LocationConfig.parse("local", set.toJson().toString()));
		assertThrows(IllegalArgumentException.class, () -> LocalLocationConfig.builder().path("relative/dir").build());
		assertThrows(IllegalArgumentException.class, () -> LocalLocationConfig.builder().path("/mnt/../etc").build());
	}
	
	@Test
	void sftpConfigIsValidatedAndRoundTrips() {
		SftpLocationConfig config = sftp().baseDirectory("artifacts/").passphrase("secret").build();
		assertEquals("artifacts", config.baseDirectory());
		assertEquals(23, config.port());
		assertEquals(config, LocationConfig.parse("sftp", config.toJson().toString()));
		assertFalse(config.toString().contains("secret"), "the secrets are never part of the string form");
		assertEquals(22, SftpLocationConfig.builder().host("example.com").username("user").password("pw").hostKeyFingerprint(FINGERPRINT).build().port());
	}
	
	@Test
	void sftpConfigRejectsInvalidValues() {
		assertThrows(IllegalArgumentException.class, () -> sftp().host(null).build());
		assertThrows(IllegalArgumentException.class, () -> sftp().host("bad host").build());
		assertThrows(IllegalArgumentException.class, () -> sftp().port(0).build());
		assertThrows(IllegalArgumentException.class, () -> sftp().username("").build());
		assertThrows(IllegalArgumentException.class, () -> sftp().baseDirectory("../escape").build());
		assertThrows(IllegalArgumentException.class, () -> sftp().hostKeyFingerprint(null).build(), "host key pinning is mandatory");
		assertThrows(IllegalArgumentException.class, () -> sftp().hostKeyFingerprint("MD5:aa:bb").build());
		assertThrows(IllegalArgumentException.class, () -> sftp().privateKey("-----BEGIN OPENSSH PRIVATE KEY-----").build(), "a key file and an inline key");
		assertThrows(IllegalArgumentException.class, () -> sftp().privateKeyPath(null).build(), "no authentication");
		assertThrows(IllegalArgumentException.class, () -> sftp().privateKeyPath(null).privateKey("not a key").build());
		assertThrows(IllegalArgumentException.class, () -> sftp().privateKeyPath("relative/key").build());
		assertThrows(IllegalArgumentException.class, () -> sftp().privateKeyPath(null).password("pw").passphrase("x").build(), "a passphrase without a key");
	}
	
	@Test
	void normalizesFingerprints() {
		assertEquals(FINGERPRINT, HostKeys.normalize("nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8="));
		assertEquals(FINGERPRINT, HostKeys.normalize(" sha256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8 "));
		assertThrows(IllegalArgumentException.class, () -> HostKeys.normalize("SHA256:short"));
	}
	
	@Test
	void buildsMigrationRequests() {
		MigrationRequest request = MigrationRequest.builder().source("a").target("b").build();
		assertTrue(request.verify());
		assertFalse(MigrationRequest.builder().source("a").target("b").verify(false).build().verify());
		assertThrows(IllegalArgumentException.class, () -> MigrationRequest.builder().source("a").target("a").build());
		assertThrows(IllegalArgumentException.class, () -> MigrationRequest.builder().target("a").build());
	}
}
