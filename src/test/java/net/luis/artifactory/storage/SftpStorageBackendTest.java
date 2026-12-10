package net.luis.artifactory.storage;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyEncryptionContext;
import org.apache.sshd.common.config.keys.writer.openssh.OpenSSHKeyPairResourceWriter;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.common.keyprovider.KeyPairProvider;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs the sftp backend against an embedded Apache MINA SSHD server with the sftp subsystem.<br>
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SftpStorageBackendTest {

	private static final String USER = "u123-sub1";
	private static final String PASSWORD = "storage-password";
	private static final String SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
	private static final Duration TIMEOUT = Duration.ofSeconds(10);

	@TempDir
	static Path directory;
	private Path serverRoot;
	private SshServer server;
	private KeyPair clientKey;
	private String fingerprint;

	@BeforeAll
	void start() throws Exception {
		this.serverRoot = Files.createDirectories(directory.resolve("server"));
		this.clientKey = KeyUtils.generateKeyPair(KeyPairProvider.SSH_ED25519, 256);
		SimpleGeneratorHostKeyProvider hostKeys = new SimpleGeneratorHostKeyProvider(directory.resolve("host-key"));
		hostKeys.setAlgorithm(KeyUtils.EC_ALGORITHM);
		this.server = SshServer.setUpDefaultServer();
		this.server.setHost("127.0.0.1");
		this.server.setPort(0);
		this.server.setKeyPairProvider(hostKeys);
		this.server.setPublickeyAuthenticator((username, key, _) -> USER.equals(username) && KeyUtils.compareKeys(key, this.clientKey.getPublic()));
		this.server.setPasswordAuthenticator((username, password, _) -> USER.equals(username) && PASSWORD.equals(password));
		this.server.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
		this.server.setFileSystemFactory(new VirtualFileSystemFactory(this.serverRoot));
		this.server.start();
		this.fingerprint = HostKeys.fingerprint(hostKeys.loadKeys(null).iterator().next().getPublic());
	}

	@AfterAll
	void stop() throws IOException {
		if (this.server != null) {
			this.server.stop(true);
		}
	}

	private String privateKey(String passphrase) throws Exception {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		OpenSSHKeyEncryptionContext encryption = null;
		if (passphrase != null) {
			encryption = new OpenSSHKeyEncryptionContext();
			encryption.setCipherName("AES");
			encryption.setCipherMode("CTR");
			encryption.setCipherType("256");
			encryption.setPassword(passphrase);
		}
		OpenSSHKeyPairResourceWriter.INSTANCE.writePrivateKey(this.clientKey, "storage", encryption, output);
		return output.toString(StandardCharsets.UTF_8);
	}

	private SftpLocationConfig.Builder config() {
		return SftpLocationConfig.builder().host("127.0.0.1").port(this.server.getPort()).username(USER).hostKeyFingerprint(this.fingerprint);
	}

	private Path temporary(String content) throws IOException {
		return Files.writeString(Files.createTempFile(directory, "upload-", ".tmp"), content);
	}

	@Test
	void fetchesTheHostKey() throws Exception {
		SftpStorageBackend.HostKey key = SftpStorageBackend.fetchHostKey("127.0.0.1", this.server.getPort(), TIMEOUT);
		assertEquals(this.fingerprint, key.fingerprint());
		assertTrue(key.type().startsWith("ecdsa-sha2-"), key.type());
	}

	@Test
	void storesReadsListsAndDeletesWithAnInlineKey() throws Exception {
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().privateKey(this.privateKey(null)).baseDirectory("artifacts").build(), TIMEOUT)) {
			assertFalse(backend.exists(SHA256));
			backend.store(this.temporary("hello"), SHA256);
			assertTrue(Files.exists(this.serverRoot.resolve("artifacts/blobs/2c/f2/" + SHA256)), "the same layout as a local location below the base directory");
			assertTrue(backend.exists(SHA256));
			assertNull(backend.localFile(SHA256));
			try (InputStream input = backend.open(SHA256)) {
				assertEquals("hello", new String(input.readAllBytes(), StandardCharsets.UTF_8));
			}
			try (InputStream input = backend.open(SHA256, 3)) {
				assertEquals("lo", new String(input.readAllBytes(), StandardCharsets.UTF_8));
			}
			// Stored content is kept, no temporary file is left behind
			backend.store(this.temporary("hello"), SHA256);
			try (Stream<Path> files = Files.list(this.serverRoot.resolve("artifacts/blobs/2c/f2"))) {
				assertEquals(List.of(SHA256), files.map(path -> path.getFileName().toString()).toList());
			}
			List<StoredObject> listed = backend.list("2c").blobs();
			assertEquals(1, listed.size());
			assertEquals(SHA256, listed.getFirst().sha256());
			assertEquals(5, listed.getFirst().size());
			assertTrue(backend.list("2d").blobs().isEmpty(), "only the given prefix is listed");
			// A temporary file left by an interrupted upload is listed apart and can be deleted
			String name = StorageBackend.temporaryName(SHA256);
			Files.writeString(this.serverRoot.resolve("artifacts/blobs/2c/f2").resolve(name), "partial");
			PrefixListing listing = backend.list("2c");
			assertEquals(1, listing.blobs().size());
			assertEquals(List.of("blobs/2c/f2/" + name), listing.parts().stream().map(PrefixListing.Part::part).toList());
			assertTrue(backend.deletePart("blobs/2c/f2/" + name));
			assertFalse(backend.deletePart("blobs/2c/f2/" + name));
			assertTrue(backend.delete(SHA256));
			assertFalse(backend.delete(SHA256));
			assertThrows(NoSuchFileException.class, () -> backend.open(SHA256));
		}
	}

	@Test
	void testsWithAnEncryptedKeyFile() throws Exception {
		Path keyFile = Files.writeString(directory.resolve("storage_key"), this.privateKey("key-passphrase"));
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().privateKeyPath(keyFile.toString()).passphrase("key-passphrase").baseDirectory("probe").build(), TIMEOUT)) {
			backend.test();
			try (Stream<Path> files = Files.list(this.serverRoot.resolve("probe/blobs"))) {
				assertEquals(0, files.count(), "the probe file is deleted");
			}
			// The embedded server does not support statvfs, the usage is unknown then
			assertNull(backend.usage());
		}
	}

	@Test
	void authenticatesWithAPassword() throws Exception {
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().password(PASSWORD).baseDirectory("password").build(), TIMEOUT)) {
			backend.test();
		}
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().password("wrong").build(), TIMEOUT)) {
			assertThrows(StorageUnavailableException.class, backend::test);
		}
	}

	@Test
	void uploadsCommitsAndMarkers() throws Exception {
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().password(PASSWORD).baseDirectory("parts").build(), TIMEOUT)) {
			assertNull(backend.readMarker());
			assertFalse(backend.hasLayout());
			backend.writeMarker("marker-id");
			assertEquals("marker-id", backend.readMarker());
			assertTrue(Files.exists(this.serverRoot.resolve("parts/.lartifactory-location")));
			
			String part = backend.upload(this.temporary("hello"), SHA256);
			assertFalse(backend.exists(SHA256), "an upload is not visible before it is committed");
			try (InputStream input = backend.openPart(part)) {
				assertEquals("hello", new String(input.readAllBytes(), StandardCharsets.UTF_8));
			}
			Files.writeString(this.serverRoot.resolve("parts/blobs/2c/f2/" + SHA256), "corrupt");
			backend.commit(part, SHA256);
			assertEquals("hello", Files.readString(this.serverRoot.resolve("parts/blobs/2c/f2/" + SHA256)), "a commit replaces the content under the final name");
			backend.discard(backend.upload(this.temporary("hello"), SHA256));
			try (Stream<Path> files = Files.list(this.serverRoot.resolve("parts/blobs/2c/f2"))) {
				assertEquals(1, files.count());
			}
			assertTrue(backend.hasLayout());
			backend.deleteMarker();
			assertNull(backend.readMarker());
		}
	}
	
	@Test
	void downloadsLeaveAChannelForWrites() throws Exception {
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().password(PASSWORD).baseDirectory("channels").build(), Duration.ofSeconds(2), () -> 2)) {
			backend.store(this.temporary("hello"), SHA256);
			try (InputStream download = backend.open(SHA256)) {
				// The only channel downloads may use is taken, another download waits and times out
				assertThrows(StorageUnavailableException.class, () -> backend.open(SHA256));
				// Writes still get the reserved channel
				assertTrue(backend.exists(SHA256));
				assertTrue(backend.delete(SHA256));
				assertEquals("hello", new String(download.readAllBytes(), StandardCharsets.UTF_8));
			}
		}
	}
	
	@Test
	void aBrokenChannelDoesNotAbortOtherTransfers() throws Exception {
		byte[] large = new byte[2 * 1024 * 1024];
		new java.util.Random(1).nextBytes(large);
		String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(large));
		Path file = Files.write(Files.createTempFile(directory, "large-", ".tmp"), large);
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().password(PASSWORD).baseDirectory("broken").build(), TIMEOUT)) {
			backend.store(file, digest);
			try (InputStream download = backend.open(digest)) {
				byte[] start = download.readNBytes(1024);
				Object session = backend.currentSession();
				backend.failNextOperation();
				assertTrue(backend.exists(digest), "the operation is retried on another channel");
				assertSame(session, backend.currentSession(), "the session is kept");
				byte[] rest = download.readAllBytes();
				assertEquals(large.length, start.length + rest.length, "the running download is not aborted");
			}
		}
	}
	
	@Test
	void rejectsAServerWithAnotherHostKey() throws Exception {
		String other = "SHA256:" + "A".repeat(43);
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().password(PASSWORD).hostKeyFingerprint(other).build(), TIMEOUT)) {
			StorageUnavailableException e = assertThrows(StorageUnavailableException.class, () -> backend.exists(SHA256));
			assertTrue(e.getMessage().contains(this.fingerprint), e.getMessage());
			assertTrue(e.getMessage().contains(other), e.getMessage());
		}
	}

	@Test
	void reconnectsAfterTheSessionBroke() throws Exception {
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().password(PASSWORD).baseDirectory("reconnect").build(), TIMEOUT)) {
			backend.store(this.temporary("hello"), SHA256);
			// Closes the sessions of the server side, the pooled channel of the backend is broken then
			this.server.getActiveSessions().forEach(session -> session.close(true));
			assertTrue(backend.exists(SHA256));
		}
	}

	@Test
	void unreachableServerIsUnavailable() throws Exception {
		int port;
		try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
			port = socket.getLocalPort();
		}
		try (SftpStorageBackend backend = new SftpStorageBackend(this.config().port(port).password(PASSWORD).build(), Duration.ofSeconds(3))) {
			assertThrows(StorageUnavailableException.class, () -> backend.exists(SHA256));
		}
		assertThrows(StorageUnavailableException.class, () -> SftpStorageBackend.fetchHostKey("127.0.0.1", port, Duration.ofSeconds(3)));
	}
}
