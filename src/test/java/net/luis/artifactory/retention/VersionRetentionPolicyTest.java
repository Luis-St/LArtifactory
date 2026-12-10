package net.luis.artifactory.retention;

import net.luis.artifactory.util.Versions;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class VersionRetentionPolicyTest {
	
	private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");
	
	private static VersionRetentionPolicy.Version version(String version, int ageDays) {
		return new VersionRetentionPolicy.Version(version, NOW.minus(Duration.ofDays(ageDays)), NOW.minus(Duration.ofDays(ageDays)), 10, false);
	}
	
	private static VersionRetentionPolicy.Version tagged(String version, int ageDays) {
		return new VersionRetentionPolicy.Version(version, NOW.minus(Duration.ofDays(ageDays)), NOW.minus(Duration.ofDays(ageDays)), 10, true);
	}
	
	private static VersionRetentionPolicy.Version snapshot(String version, int ageDays, int lastBuildDays) {
		return new VersionRetentionPolicy.Version(version, NOW.minus(Duration.ofDays(ageDays)), NOW.minus(Duration.ofDays(lastBuildDays)), 10, false);
	}
	
	private static VersionRetentionPolicy.Builder policy() {
		return VersionRetentionPolicy.builder().keepLast(0).maxAgeDays(0).snapshotBuilds(0).snapshotMaxAgeDays(0).dryRun(false);
	}
	
	private static List<String> selected(VersionRetentionPolicy policy, List<VersionRetentionPolicy.Version> versions, Comparator<String> order, boolean maven) {
		return policy.selectVersions(versions, order, maven, NOW).stream().map(VersionRetentionPolicy.Version::version).toList();
	}
	
	private static VersionRetentionPolicy.SnapshotBuild build(int number) {
		return new VersionRetentionPolicy.SnapshotBuild("20261201.12000" + number, number, 5, List.of("lib-1.0-20261201.12000" + number + "-" + number + ".jar"));
	}
	
	@Test
	void theLastVersionsAreKept() {
		List<VersionRetentionPolicy.Version> versions = List.of(version("1.0.0", 50), version("1.1.0", 40), version("1.2.0", 30), version("1.3.0", 20));
		assertEquals(List.of("1.0.0", "1.1.0"), selected(policy().keepLast(2).build(), versions, Versions.SEMVER, false), "oldest first");
		assertEquals(List.of(), selected(policy().keepLast(4).build(), versions, Versions.SEMVER, false));
	}
	
	@Test
	void versionsOlderThanTheMaximumAgeAreDeleted() {
		List<VersionRetentionPolicy.Version> versions = List.of(version("1.0.0", 50), version("1.1.0", 40), version("1.2.0", 30), version("1.3.0", 20));
		assertEquals(List.of("1.0.0", "1.1.0"), selected(policy().maxAgeDays(35).build(), versions, Versions.SEMVER, false));
	}
	
	@Test
	void bothRulesMustAgree() {
		List<VersionRetentionPolicy.Version> versions = List.of(version("1.0.0", 50), version("1.1.0", 40), version("1.2.0", 30), version("1.3.0", 20));
		assertEquals(List.of("1.0.0"), selected(policy().keepLast(2).maxAgeDays(45).build(), versions, Versions.SEMVER, false), "beyond the last two and older than 45 days");
		assertEquals(List.of("1.0.0", "1.1.0"), selected(policy().keepLast(2).maxAgeDays(10).build(), versions, Versions.SEMVER, false), "the last two are kept although they are old");
	}
	
	@Test
	void withoutARuleNothingIsDeleted() {
		List<VersionRetentionPolicy.Version> versions = List.of(version("1.0.0", 5000), version("1.1.0", 4000));
		assertEquals(List.of(), selected(policy().build(), versions, Versions.SEMVER, false));
	}
	
	@Test
	void theNewestVersionIsNeverDeleted() {
		List<VersionRetentionPolicy.Version> versions = List.of(version("2.0.0", 50), version("1.0.1", 40));
		assertEquals(List.of(), selected(policy().maxAgeDays(1).build(), versions, Versions.SEMVER, false), "the highest and the most recently uploaded version are kept");
		assertEquals(List.of("2.0.0"), selected(policy().maxAgeDays(1).build(), versions, null, false), "without a version order only the most recent upload is the newest");
		assertEquals(List.of(), selected(policy().maxAgeDays(1).build(), List.of(version("1.0.0", 500)), Versions.SEMVER, false), "a single version is always kept");
		List<VersionRetentionPolicy.Version> equal = List.of(version("1.0.0+b", 50), version("1.0.0+a", 40), version("0.9.0", 30));
		assertEquals(List.of(), selected(policy().maxAgeDays(1).build(), equal, Versions.SEMVER, false), "every version the order ranks highest is kept");
	}
	
	@Test
	void taggedVersionsAreNeverDeleted() {
		List<VersionRetentionPolicy.Version> versions = List.of(tagged("1.0.0", 50), version("1.1.0", 40), version("1.2.0", 30));
		assertEquals(List.of("1.1.0"), selected(policy().keepLast(1).build(), versions, Versions.SEMVER, false));
	}
	
	@Test
	void versionsMatchingAKeepPatternAreNeverDeleted() {
		List<VersionRetentionPolicy.Version> versions = List.of(version("1.0.0", 50), version("1.0.1-lts", 45), version("2.0.0", 40), version("3.0.0", 30));
		assertEquals(List.of("2.0.0"), selected(policy().keepLast(1).keepPatterns("1.0.?, *-lts").build(), versions, Versions.SEMVER, false));
	}
	
	@Test
	void anUncomparableVersionKeepsThePackage() {
		Comparator<String> broken = (_, _) -> {
			throw new IllegalStateException("not comparable");
		};
		assertEquals(List.of(), selected(policy().keepLast(1).build(), List.of(version("a", 50), version("b", 40)), broken, false));
	}
	
	@Test
	void mavenSnapshotsFollowTheirOwnRules() {
		List<VersionRetentionPolicy.Version> versions = List.of(version("0.9", 300), version("1.0", 200), snapshot("1.1-SNAPSHOT", 190, 100), snapshot("1.2-SNAPSHOT", 90, 60),
			snapshot("2.0-SNAPSHOT", 80, 50));
		VersionRetentionPolicy policy = policy().keepLast(1).snapshotMaxAgeDays(55).build();
		assertEquals(List.of("0.9", "1.1-SNAPSHOT", "1.2-SNAPSHOT"), selected(policy, versions, Versions.MAVEN, true),
			"releases keep their newest release, snapshots keep their newest snapshot");
		assertEquals(List.of("0.9", "1.0", "1.1-SNAPSHOT", "1.2-SNAPSHOT"), selected(policy, versions, Versions.MAVEN, false), "without the snapshot rules every version counts");
		assertEquals(List.of("0.9"), selected(policy().keepLast(1).build(), versions, Versions.MAVEN, true), "snapshots are kept without a snapshot maximum age");
		assertEquals(List.of("1.1-SNAPSHOT"), selected(policy().snapshotMaxAgeDays(70).build(), versions, Versions.MAVEN, true), "the time of the last build counts");
	}
	
	@Test
	void theLastSnapshotBuildsAreKept() {
		List<VersionRetentionPolicy.SnapshotBuild> builds = List.of(build(3), build(1), build(4), build(2));
		List<Integer> deleted = policy().snapshotBuilds(2).build().selectBuilds(builds).stream().map(VersionRetentionPolicy.SnapshotBuild::buildNumber).toList();
		assertEquals(List.of(1, 2), deleted, "oldest first, the two highest build numbers are kept");
		assertEquals(List.of(), policy().snapshotBuilds(0).build().selectBuilds(builds), "0 keeps every build");
		assertEquals(List.of(), policy().snapshotBuilds(4).build().selectBuilds(builds));
		assertEquals(List.of(), policy().snapshotBuilds(1).build().selectBuilds(List.of(build(7))), "the newest build is never deleted");
		assertEquals("20261201.120003-3", build(3).name());
	}
	
	@Test
	void builderValidatesAndDefaultsToADryRun() {
		VersionRetentionPolicy defaults = VersionRetentionPolicy.builder().build();
		assertTrue(defaults.dryRun());
		assertEquals(VersionRetentionPolicy.DEFAULT_KEEP_LAST, defaults.keepLast());
		assertNull(defaults.maxAge());
		assertEquals(VersionRetentionPolicy.DEFAULT_SNAPSHOT_BUILDS, defaults.snapshotBuilds());
		assertEquals(Duration.ofDays(VersionRetentionPolicy.DEFAULT_SNAPSHOT_MAX_AGE_DAYS), defaults.snapshotMaxAge());
		assertEquals(VersionPatterns.NONE, defaults.keepPatterns());
		assertThrows(IllegalArgumentException.class, () -> VersionRetentionPolicy.builder().keepLast(-1));
		assertThrows(IllegalArgumentException.class, () -> VersionRetentionPolicy.builder().keepLast(VersionRetentionPolicy.MAX_KEEP_LAST + 1));
		assertThrows(IllegalArgumentException.class, () -> VersionRetentionPolicy.builder().maxAgeDays(-1));
		assertThrows(IllegalArgumentException.class, () -> VersionRetentionPolicy.builder().snapshotBuilds(-1));
		assertThrows(IllegalArgumentException.class, () -> VersionRetentionPolicy.builder().snapshotMaxAgeDays(VersionRetentionPolicy.MAX_AGE_DAYS + 1));
		assertThrows(IllegalArgumentException.class, () -> VersionRetentionPolicy.builder().keepPatterns("1.0 2.0"));
	}
	
	private static VersionRetentionPolicy.GroupedFile file(String version, String group, int ageDays) {
		return new VersionRetentionPolicy.GroupedFile(version, group, NOW.minus(Duration.ofDays(ageDays)), 10);
	}
	
	private static List<String> grouped(VersionRetentionPolicy policy, List<VersionRetentionPolicy.GroupedFile> files, Set<String> tagged) {
		return policy.selectGrouped(files, tagged, Versions.DEBIAN, NOW).stream().map(selected -> selected.version().version() + " " + selected.group()).toList();
	}
	
	@Test
	void groupedVersionsAreRetainedPerGroup() {
		List<VersionRetentionPolicy.GroupedFile> files = List.of(file("1.0-1", "old/main", 60), file("1.0-1", "stable/main", 50), file("2.0-1", "stable/main", 40),
			file("2.0-1", "stable/main", 39), file("3.0-1", "testing/main", 10));
		assertEquals(List.of("1.0-1 stable/main"), grouped(policy().keepLast(1).build(), files, Set.of()),
			"a newer version in another group never removes a version from its group");
		assertEquals(List.of(), grouped(policy().keepLast(1).build(), files, Set.of("1.0-1")), "a tagged version is kept in every group");
		assertEquals(List.of("1.0-1 stable/main"), grouped(policy().maxAgeDays(45).build(), files, Set.of()),
			"the age in a group is the first upload to it, the only version of a group is its newest one");
	}
	
	@Test
	void theHighestDebianVersionOfAGroupIsKept() {
		List<VersionRetentionPolicy.GroupedFile> files = List.of(file("10.0-1", "stable/main", 50), file("9.0-1", "stable/main", 40), file("1:0.5-1", "stable/main", 45));
		assertEquals(List.of("10.0-1 stable/main"), grouped(policy().keepLast(1).build(), files, Set.of()), "the epoch makes 1:0.5-1 the highest, 9.0-1 is the most recent upload");
	}
}
