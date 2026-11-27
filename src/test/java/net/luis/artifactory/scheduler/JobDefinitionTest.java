package net.luis.artifactory.scheduler;

import net.luis.artifactory.settings.Setting;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class JobDefinitionTest {
	
	private static final JobTask TASK = _ -> null;
	
	@Test
	void builderAppliesDefaults() {
		JobDefinition job = JobDefinition.builder("integrity-check", "Integrity check", TASK).build();
		assertEquals(Duration.ofHours(1), job.interval());
		assertTrue(job.enabled());
		assertFalse(job.perRepository());
		assertEquals("jobs.integrity-check.enabled", JobScheduler.enabledKey(job.name()));
		assertEquals("jobs.integrity-check.interval", JobScheduler.intervalKey(job.name()));
	}
	
	@Test
	void jobsPerRepositoryCarryTheirSettings() {
		Setting<Long> depth = Setting.number("jobs.integrity-check.depth", "Integrity check", "Depth", "Description", 1L, 1, 3, "");
		JobDefinition job = JobDefinition.builder("integrity-check", "Integrity check", TASK).enabled(false).perRepository(true, depth).build();
		assertTrue(job.perRepository());
		assertTrue(job.repositoryEnabled());
		assertEquals(1, job.repositorySettings().size());
	}
	
	@Test
	void namesAndIntervalsAreValidated() {
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("Integrity Check", "Label", TASK).build());
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("check", "Label", TASK).interval(Duration.ofSeconds(30)).build());
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("check", "Label", TASK).interval(Duration.ofDays(8)).build());
	}
}
