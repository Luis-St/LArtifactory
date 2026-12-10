package net.luis.artifactory.retention;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RetentionSummaryTest {
	
	@Test
	void sizesAreFormattedWithBinaryUnits() {
		assertEquals("0 B", RetentionSummary.formatBytes(0));
		assertEquals("1023 B", RetentionSummary.formatBytes(1023));
		assertEquals("1.0 KB", RetentionSummary.formatBytes(1024));
		assertEquals("1.5 MB", RetentionSummary.formatBytes(1024 * 1024 * 3 / 2));
	}
	
	@Test
	void theSummaryNamesWhatWasDeletedPerRepository() {
		RetentionSummary summary = new RetentionSummary("versions");
		summary.repository("releases", false);
		summary.deleted("releases", "lib 1.0.0", 1024);
		summary.deleted("releases", "lib 1.1.0", 1024);
		summary.repository("staging", true);
		summary.deleted("staging", "app 0.1.0", 10);
		summary.repository("empty", false);
		summary.note("Something to note");
		assertEquals(2, summary.deletedCount());
		assertEquals(1, summary.plannedCount());
		assertEquals("Deleted 2 versions (2.0 KB) in 2 repositories, dry run would delete 1 versions (10 B) in 1 repository. releases: 2 (2.0 KB) lib 1.0.0, lib 1.1.0. "
			+ "staging (dry run): 1 (10 B) app 0.1.0. Something to note", summary.toString());
	}
	
	@Test
	void longListsAreTruncated() {
		RetentionSummary summary = new RetentionSummary("cached files");
		summary.repository("proxy", true);
		for (int i = 0; i < RetentionSummary.MAX_NAMES + 5; i++) {
			summary.deleted("proxy", "file-" + i, 1);
		}
		String text = summary.toString();
		assertTrue(text.startsWith("Dry run would delete 15 cached files (15 B) in 1 repository. proxy (dry run): 15 (15 B) file-0, file-1"), text);
		assertTrue(text.endsWith("file-9 and 5 more"), text);
		assertFalse(text.contains("file-10"), text);
	}
	
	@Test
	void aRunWithoutRepositoriesSaysSo() {
		assertEquals("No repository has the job enabled", new RetentionSummary("versions").toString());
	}
}
