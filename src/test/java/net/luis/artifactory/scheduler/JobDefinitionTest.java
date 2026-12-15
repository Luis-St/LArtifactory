package net.luis.artifactory.scheduler;

import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.settings.RepositoryScope;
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
	void jobsPerRepositoryApplyToTheirScope() {
		Setting<Long> depth = Setting.number("jobs.integrity-check.depth", "Integrity check", "Depth", "Description", 1L, 1, 3, "");
		Setting<Long> snapshots = Setting.number("jobs.integrity-check.snapshots", "Integrity check", "Snapshots", "Description", 1L, 1, 3, "");
		RepositoryScope local = RepositoryScope.of(RepositoryClass.LOCAL);
		JobDefinition job = JobDefinition.builder("integrity-check", "Integrity check", TASK).perRepository(false, depth)
			.repositorySetting(snapshots, RepositoryScope.ALL.types(RepositoryType.MAVEN)).appliesTo(local).build();
		assertFalse(job.repositoryEnabled());
		assertEquals(2, job.repositorySettings().size());
		assertEquals(local, job.repositoryScope());
		assertEquals(local, job.scopeOf(depth), "a setting without a scope of its own has the scope of the job");
		assertEquals(local.types(RepositoryType.MAVEN), job.scopeOf(snapshots), "the scope of a setting is narrowed by the scope of the job");
		assertEquals(RepositoryScope.ALL, JobDefinition.builder("check", "Label", TASK).build().repositoryScope());
	}
	
	@Test
	void scopesAreValidated() {
		Setting<Long> depth = Setting.number("jobs.check.depth", "Check", "Depth", "Description", 1L, 1, 3, "");
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("check", "Label", TASK).appliesTo(RepositoryScope.of(RepositoryClass.LOCAL)).build(),
			"only a job per repository has a scope");
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("check", "Label", TASK).repositorySetting(depth, RepositoryScope.ALL).build(),
			"only a job per repository has repository settings");
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("check", "Label", TASK).perRepository(false).appliesTo(RepositoryScope.of(RepositoryClass.LOCAL))
			.repositorySetting(depth, RepositoryScope.of(RepositoryClass.REMOTE)).build(), "a setting must apply to a repository of the job");
	}
	
	@Test
	void jobsPerRepositoryCanBeLimitedToSomeRepositories() {
		Setting<Boolean> repair = Setting.flag("integrity.repair", "Integrity check", "Repair", "Description", true);
		JobDefinition job = JobDefinition.builder("integrity-check", "Integrity check", TASK).perRepository(true)
			.appliesTo(RepositoryScope.of(RepositoryClass.LOCAL, RepositoryClass.REMOTE)).repositorySetting(repair, RepositoryScope.of(RepositoryClass.REMOTE)).build();
		assertTrue(job.repositoryScope().includes(RepositoryType.MAVEN, RepositoryClass.LOCAL));
		assertFalse(job.repositoryScope().includes(RepositoryType.MAVEN, RepositoryClass.VIRTUAL));
		assertEquals(1, job.repositorySettings().size());
		assertTrue(job.scopeOf(repair).includes(RepositoryType.MAVEN, RepositoryClass.REMOTE));
		assertFalse(job.scopeOf(repair).includes(RepositoryType.MAVEN, RepositoryClass.LOCAL));
		assertTrue(JobDefinition.builder("check", "Label", TASK).build().repositoryScope().includes(RepositoryType.GENERIC, RepositoryClass.VIRTUAL), "a job without scope applies to every repository");
	}
	
	@Test
	void namesAndIntervalsAreValidated() {
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("Integrity Check", "Label", TASK).build());
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("check", "Label", TASK).interval(Duration.ofSeconds(30)).build());
		assertThrows(IllegalArgumentException.class, () -> JobDefinition.builder("check", "Label", TASK).interval(Duration.ofDays(8)).build());
	}
}
