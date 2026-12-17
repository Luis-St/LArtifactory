package net.luis.artifactory.backup;

import net.luis.artifactory.http.HttpError;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the parts of the backup service that need no database.<br>
 */
class BackupServiceTest {
	
	@Test
	void parsesTheRepositoriesOfScheduledBackups() {
		assertEquals(List.of(), BackupService.parseRepositories(null));
		assertEquals(List.of(), BackupService.parseRepositories(" , "));
		assertEquals(List.of("releases", "npm-local"), BackupService.parseRepositories(" releases,npm-local , releases"));
	}
	
	@Test
	void thePassphraseOfTheServerIsOnlyUsedWhenAskedFor() {
		assertNull(BackupService.resolvePassphrase(null, false, "server passphrase"));
		assertNull(BackupService.resolvePassphrase("", false, "server passphrase"));
		assertEquals("typed passphrase", BackupService.resolvePassphrase("typed passphrase", false, "server passphrase"));
		assertEquals("server passphrase", BackupService.resolvePassphrase(null, true, "server passphrase"));
		assertEquals(400, assertThrows(HttpError.class, () -> BackupService.resolvePassphrase("typed passphrase", true, "server passphrase")).status());
		HttpError missing = assertThrows(HttpError.class, () -> BackupService.resolvePassphrase(null, true, null));
		assertEquals(400, missing.status());
		assertTrue(missing.getMessage().contains("ARTIFACTORY_BACKUP_PASSPHRASE"), missing.getMessage());
	}
	
	@Test
	void archivesAreBusyWhileExportedOrImported() {
		BackupArchive archive = new BackupArchive("20261215-120000-abcdef", BackupArchive.EXPORT, BackupArchive.COMPLETED, Instant.EPOCH, "admin", null, 1, true,
			BackupManifest.FULL, List.of(), BackupOptions.DEFAULT, null, null, List.of(), null, null);
		assertFalse(archive.busy());
		assertEquals("lartifactory-full-20261215-120000-abcdef.tar.enc", archive.fileName());
		assertTrue(archive.withStatus(BackupArchive.RUNNING, null, 0, null, null, List.of()).busy());
		ImportReport running = new ImportReport(BackupArchive.RUNNING, BackupManifest.FULL, null, Instant.EPOCH, "admin", null, List.of(), Map.of(), 0, 0, List.of(), null);
		assertTrue(archive.withImport(running).busy());
		assertTrue(archive.withVerification(new Verification(BackupArchive.RUNNING, Instant.EPOCH, "admin", null, 0, 0, null)).busy());
		assertFalse(archive.withVerification(new Verification(BackupArchive.FAILED, Instant.EPOCH, "admin", Instant.EPOCH, 0, 0, "damaged")).busy());
	}
	
	@Test
	void anUploadWithoutLengthStopsAtTheAvailableSpace() {
		// A chunked upload has no declared length, a body without end must not be copied until the disk is full
		InputStream endless = new InputStream() {
			
			@Override
			public int read() {
				return 0;
			}
			
			@Override
			public int read(byte[] buffer, int offset, int length) {
				return length;
			}
		};
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		HttpError error = assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(HttpError.class, () -> BackupService.copyBounded(endless, output, 1024 * 1024)));
		assertEquals(507, error.status());
		assertTrue(output.size() <= 1024 * 1024, output.size() + " bytes were written");
	}
	
	@Test
	void anExportThatDoesNotFitIsRefusedBeforeItWrites() throws Exception {
		long reserve = BackupExporter.SPACE_RESERVE;
		BackupExporter.requireSpace(1000, reserve + 1000);
		IOException error = assertThrows(IOException.class, () -> BackupExporter.requireSpace(1001, reserve + 1000));
		assertTrue(error.getMessage().contains("1000 bytes available"), error.getMessage());
		assertThrows(IOException.class, () -> BackupExporter.requireSpace(1, reserve - 1));
	}
	
	@Test
	void anUploadThatFitsIsCopiedWhole() throws Exception {
		byte[] archive = new byte[200 * 1024];
		new java.util.Random(5).nextBytes(archive);
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		assertEquals(archive.length, BackupService.copyBounded(new ByteArrayInputStream(archive), output, archive.length));
		assertArrayEquals(archive, output.toByteArray());
	}
}
