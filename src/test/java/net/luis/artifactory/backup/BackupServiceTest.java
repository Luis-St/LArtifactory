package net.luis.artifactory.backup;

import org.junit.jupiter.api.Test;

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
}
