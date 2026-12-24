package net.luis.artifactory.backup;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks which tables a backup carries.<br>
 */
class BackupTableTest {
	
	private static List<String> tables(boolean full, BackupOptions options) {
		return BackupTable.ALL.stream().filter(table -> table.includedIn(full, options)).map(BackupTable::name).toList();
	}
	
	@Test
	void fullBackupsCarryTheInstanceAndRepositoriesOnlyTheirOwnRows() {
		BackupOptions none = new BackupOptions(false, false, false, false);
		List<String> full = tables(true, none);
		assertTrue(full.containsAll(List.of("users", "mail_notifications", "tokens", "user_groups", "instance_settings", "webhooks", "access_grants", "files")));
		assertFalse(full.contains("audit_log"));
		assertFalse(full.contains("download_stats"));
		assertFalse(full.contains("remote_metadata"));
		List<String> repositories = tables(false, none);
		assertFalse(repositories.contains("users"));
		assertFalse(repositories.contains("webhooks"), "webhooks belong to the instance");
		assertFalse(repositories.contains("access_grants"));
		assertTrue(repositories.containsAll(List.of("repositories", "repository_kinds", "files", "package_versions", "trusted_keys")));
		assertTrue(tables(false, new BackupOptions(true, true, true, true)).containsAll(List.of("access_grants", "download_stats", "remote_metadata")));
		assertFalse(tables(false, new BackupOptions(true, true, true, true)).contains("audit_log"), "the audit log is only part of a full backup");
	}
	
	@Test
	void everyTableIsListedOnceAndRepositoryTablesHaveAColumn() {
		Set<String> names = new HashSet<>();
		for (BackupTable table : BackupTable.ALL) {
			assertTrue(names.add(table.name()), table.name());
			assertTrue(table.instance() || table.repositoryColumn() != null, table.name());
			assertFalse(BackupTable.DERIVED.contains(table.name()), table.name());
		}
		assertEquals("repositories", BackupTable.ALL.stream().filter(table -> !table.instance()).findFirst().orElseThrow().name(), "repositories are restored before their rows");
		assertTrue(BackupTable.byName("files").isPresent());
		assertTrue(BackupTable.byName("sessions").isEmpty());
	}
}
