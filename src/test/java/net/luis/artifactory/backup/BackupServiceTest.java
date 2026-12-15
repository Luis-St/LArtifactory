package net.luis.artifactory.backup;

import net.luis.artifactory.http.HttpError;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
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
	void archivesAreBusyWhileExportedOrImported() {
		BackupArchive archive = new BackupArchive("20261215-120000-abcdef", BackupArchive.EXPORT, BackupArchive.COMPLETED, Instant.EPOCH, "admin", null, 1, true,
			BackupManifest.FULL, List.of(), BackupOptions.DEFAULT, null, null, List.of(), null);
		assertFalse(archive.busy());
		assertEquals("lartifactory-full-20261215-120000-abcdef.tar.enc", archive.fileName());
		assertTrue(archive.withStatus(BackupArchive.RUNNING, null, 0, null, null, List.of()).busy());
		ImportReport running = new ImportReport(BackupArchive.RUNNING, BackupManifest.FULL, null, Instant.EPOCH, "admin", null, List.of(), Map.of(), 0, 0, List.of(), null);
		assertTrue(archive.withImport(running).busy());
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
	void anUploadThatFitsIsCopiedWhole() throws Exception {
		byte[] archive = new byte[200 * 1024];
		new java.util.Random(5).nextBytes(archive);
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		assertEquals(archive.length, BackupService.copyBounded(new ByteArrayInputStream(archive), output, archive.length));
		assertArrayEquals(archive, output.toByteArray());
	}
}
