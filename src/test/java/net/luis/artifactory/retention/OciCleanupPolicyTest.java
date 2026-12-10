package net.luis.artifactory.retention;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class OciCleanupPolicyTest {
	
	private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");
	private static final OciCleanupPolicy POLICY = OciCleanupPolicy.builder().minAgeDays(7).dryRun(false).build();
	
	private static OciCleanupPolicy.Manifest manifest(String digest, int ageDays) {
		return new OciCleanupPolicy.Manifest(digest, NOW.minus(Duration.ofDays(ageDays)), 100, List.of(), null, true);
	}
	
	private static OciCleanupPolicy.Manifest index(String digest, int ageDays, String... children) {
		return new OciCleanupPolicy.Manifest(digest, NOW.minus(Duration.ofDays(ageDays)), 100, List.of(children), null, true);
	}
	
	private static OciCleanupPolicy.Manifest referrer(String digest, int ageDays, String subject) {
		return new OciCleanupPolicy.Manifest(digest, NOW.minus(Duration.ofDays(ageDays)), 100, List.of(), subject, true);
	}
	
	private static List<String> selected(List<OciCleanupPolicy.Manifest> manifests, Map<String, String> tags) {
		return POLICY.select(manifests, tags, NOW).stream().map(OciCleanupPolicy.Manifest::digest).toList();
	}
	
	@Test
	void untaggedManifestsOlderThanTheMinimumAgeAreDeleted() {
		List<OciCleanupPolicy.Manifest> manifests = List.of(manifest("tagged", 30), manifest("old", 30), manifest("older", 40), manifest("young", 6), manifest("edge", 7));
		assertEquals(List.of("older", "old"), selected(manifests, Map.of("1.0", "tagged")), "oldest first, a tagged, a young manifest and one of exactly the minimum age are kept");
	}
	
	@Test
	void everyTagProtectsItsManifest() {
		List<OciCleanupPolicy.Manifest> manifests = List.of(manifest("release", 30), manifest("latest", 30), manifest("feature", 30));
		assertEquals(List.of(), selected(manifests, Map.of("1.0", "release", "latest", "latest", "feature-dev", "feature")), "mutable tags protect as well");
		assertEquals(List.of("release"), selected(manifests, Map.of("latest", "latest", "feature-dev", "feature")));
	}
	
	@Test
	void manifestsOfAKeptIndexAreKept() {
		List<OciCleanupPolicy.Manifest> manifests = List.of(index("index", 30, "amd64", "arm64"), manifest("amd64", 30), manifest("arm64", 30), manifest("other", 30));
		assertEquals(List.of("other"), selected(manifests, Map.of("1.0", "index")));
		assertEquals(List.of("amd64", "arm64", "index", "other"), selected(manifests, Map.of()), "an untagged index is deleted together with its manifests");
		List<OciCleanupPolicy.Manifest> young = List.of(index("index", 1, "amd64"), manifest("amd64", 30));
		assertEquals(List.of(), selected(young, Map.of()), "a young index keeps its old manifests");
	}
	
	@Test
	void referrersOfKeptManifestsAreKept() {
		List<OciCleanupPolicy.Manifest> manifests = List.of(manifest("image", 30), referrer("signature", 30, "image"), referrer("signature-of-signature", 30, "signature"),
			manifest("orphan", 30), referrer("orphan-sbom", 30, "orphan"));
		assertEquals(List.of("orphan", "orphan-sbom"), selected(manifests, Map.of("1.0", "image")), "a referrer of a deleted manifest is deleted as well");
	}
	
	@Test
	void referrersOfTheManifestsOfAKeptIndexAreKept() {
		List<OciCleanupPolicy.Manifest> manifests = List.of(index("index", 30, "amd64"), manifest("amd64", 30), referrer("attestation", 30, "amd64"));
		assertEquals(List.of(), selected(manifests, Map.of("1.0", "index")));
	}
	
	@Test
	void theSubjectOfAKeptReferrerIsKept() {
		List<OciCleanupPolicy.Manifest> manifests = List.of(manifest("image", 30), referrer("signature", 30, "image"));
		assertEquals(List.of(), selected(manifests, Map.of("sig", "signature")));
		List<OciCleanupPolicy.Manifest> young = List.of(manifest("image", 30), referrer("signature", 1, "image"));
		assertEquals(List.of(), selected(young, Map.of()), "a young referrer keeps its subject");
	}
	
	@Test
	void anUnreadableManifestKeepsItsImage() {
		List<OciCleanupPolicy.Manifest> manifests = List.of(new OciCleanupPolicy.Manifest("broken-index", NOW.minus(Duration.ofDays(30)), 100, List.of(), null, false), manifest("old", 30));
		assertEquals(List.of(), selected(manifests, Map.of("1.0", "broken-index")), "the tagged index could not be read, the old manifest may be one of its manifests");
		assertEquals(List.of(), selected(manifests, Map.of()));
	}
	
	@Test
	void referencesToUnknownManifestsAreIgnored() {
		List<OciCleanupPolicy.Manifest> manifests = List.of(index("index", 30, "missing"), referrer("referrer", 30, "missing"));
		assertEquals(List.of("index", "referrer"), selected(manifests, Map.of("gone", "deleted-digest")));
	}
	
	@Test
	void builderValidatesAndDefaultsToADryRun() {
		OciCleanupPolicy defaults = OciCleanupPolicy.builder().build();
		assertTrue(defaults.dryRun(), "deleting is destructive, a policy is a dry run unless it says otherwise");
		assertEquals(Duration.ofDays(OciCleanupPolicy.DEFAULT_MIN_AGE_DAYS), defaults.minAge());
		assertThrows(IllegalArgumentException.class, () -> OciCleanupPolicy.builder().minAgeDays(0));
		assertThrows(IllegalArgumentException.class, () -> OciCleanupPolicy.builder().minAgeDays(OciCleanupPolicy.MAX_MIN_AGE_DAYS + 1));
		assertThrows(IllegalArgumentException.class, () -> new OciCleanupPolicy(Duration.ofHours(1), true));
	}
}
