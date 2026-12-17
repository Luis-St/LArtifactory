package net.luis.artifactory.backup;

import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.TarWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that a verification reads a whole archive and refuses damaged and incomplete ones, without a database.<br>
 */
class BackupVerifierTest {
	
	private static final byte[] BLOB = "the content of a blob".getBytes(StandardCharsets.UTF_8);
	private static final String ROWS = "{\"name\":\"releases\"}\n{\"name\":\"snapshots\"}\n";
	
	@TempDir
	Path directory;
	
	private static String sha256(byte[] content) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
	}
	
	/**
	 * Writes an archive with one blob and two rows of repositories, the manifest declares the given numbers.<br>
	 */
	private Path archive(byte[] blob, long declaredRows, String passphrase) throws Exception {
		BackupManifest manifest = new BackupManifest(BackupManifest.FORMAT, "1.0.0", BackupExporter.schemaVersion(), Instant.EPOCH, "admin", BackupManifest.REPOSITORIES, List.of(),
			BackupOptions.DEFAULT, Map.of("repositories", declaredRows), 1, BLOB.length, List.of(), List.of());
		Path file = this.directory.resolve("archive-" + System.nanoTime());
		try (OutputStream output = passphrase == null ? Files.newOutputStream(file) : BackupCipher.encrypt(Files.newOutputStream(file), passphrase); TarWriter tar = new TarWriter(output)) {
			tar.file(BackupManifest.ENTRY, Json.MAPPER.writeValueAsBytes(manifest), 0);
			tar.file("blobs/" + sha256(BLOB), blob, 0);
			tar.file("data/repositories.jsonl", ROWS.getBytes(StandardCharsets.UTF_8), 0);
		}
		return file;
	}
	
	@Test
	void anIntactArchiveIsReadToItsEnd() throws Exception {
		Progress progress = new Progress();
		BackupVerifier.Result result = BackupVerifier.verify(this.archive(BLOB, 2, null), null, progress, () -> false);
		assertEquals(1, result.blobs());
		assertEquals(BLOB.length, result.blobBytes());
		assertEquals(2, result.rows());
		assertTrue(progress.snapshot().done() > 0);
	}
	
	@Test
	void anEncryptedArchiveNeedsItsPassphrase() throws Exception {
		Path archive = this.archive(BLOB, 2, "a long backup passphrase");
		assertEquals(1, BackupVerifier.verify(archive, "a long backup passphrase", new Progress(), () -> false).blobs());
		assertThrows(IllegalArgumentException.class, () -> BackupVerifier.verify(archive, null, new Progress(), () -> false));
		assertThrows(BackupCipher.WrongPassphraseException.class, () -> BackupVerifier.verify(archive, "another long passphrase", new Progress(), () -> false));
	}
	
	@Test
	void aBlobThatDoesNotMatchItsDigestIsRefused() throws Exception {
		byte[] damaged = BLOB.clone();
		damaged[0] ^= 1;
		IOException error = assertThrows(IOException.class, () -> BackupVerifier.verify(this.archive(damaged, 2, null), null, new Progress(), () -> false));
		assertTrue(error.getMessage().contains("does not match its sha256"), error.getMessage());
	}
	
	@Test
	void rowsMissingFromTheArchiveAreRefused() throws Exception {
		IOException error = assertThrows(IOException.class, () -> BackupVerifier.verify(this.archive(BLOB, 3, null), null, new Progress(), () -> false));
		assertTrue(error.getMessage().contains("the table repositories has 2 of its 3 rows"), error.getMessage());
	}
	
	@Test
	void aTruncatedArchiveIsRefused() throws Exception {
		Path archive = this.archive(BLOB, 2, null);
		byte[] bytes = Files.readAllBytes(archive);
		Files.write(archive, java.util.Arrays.copyOf(bytes, 1024));
		assertThrows(IOException.class, () -> BackupVerifier.verify(archive, null, new Progress(), () -> false));
	}
}
