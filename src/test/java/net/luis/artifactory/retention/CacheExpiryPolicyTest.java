package net.luis.artifactory.retention;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CacheExpiryPolicyTest {
	
	private static final Instant NOW = Instant.parse("2026-12-09T12:00:00Z");
	
	private static Instant daysAgo(int days) {
		return NOW.minus(Duration.ofDays(days));
	}
	
	private static List<String> paths(List<CacheExpiryPolicy.CachedFile> files) {
		return files.stream().map(CacheExpiryPolicy.CachedFile::path).toList();
	}
	
	@Test
	void filesNotDownloadedForTheIdleTimeExpire() {
		CacheExpiryPolicy policy = CacheExpiryPolicy.builder().maxIdleDays(30).build();
		List<CacheExpiryPolicy.CachedFile> files = List.of(
			new CacheExpiryPolicy.CachedFile("recent", 10, daysAgo(100), daysAgo(1)),
			new CacheExpiryPolicy.CachedFile("idle", 10, daysAgo(100), daysAgo(40)),
			new CacheExpiryPolicy.CachedFile("never-downloaded-old", 10, daysAgo(31), null),
			new CacheExpiryPolicy.CachedFile("never-downloaded-new", 10, daysAgo(2), null),
			new CacheExpiryPolicy.CachedFile("cached-again", 10, daysAgo(1), daysAgo(50))
		);
		assertEquals(List.of("idle", "never-downloaded-old"), paths(policy.select(files, NOW)), "least recently used first, the cache time counts if it is later");
	}
	
	@Test
	void theLeastRecentlyUsedFilesAreEvictedBeyondTheMaximumSize() {
		CacheExpiryPolicy policy = CacheExpiryPolicy.builder().maxIdleDays(0).maxSize(25).build();
		List<CacheExpiryPolicy.CachedFile> files = List.of(
			new CacheExpiryPolicy.CachedFile("a", 10, daysAgo(5), daysAgo(1)),
			new CacheExpiryPolicy.CachedFile("b", 10, daysAgo(5), daysAgo(3)),
			new CacheExpiryPolicy.CachedFile("c", 10, daysAgo(5), daysAgo(2)),
			new CacheExpiryPolicy.CachedFile("d", 5, daysAgo(4), null)
		);
		assertEquals(List.of("d", "b"), paths(policy.select(files, NOW)), "evicted until the remaining 20 bytes fit into 25");
		assertEquals(List.of(), CacheExpiryPolicy.builder().maxIdleDays(0).maxSize(35).build().select(files, NOW), "a cache that fits keeps everything");
	}
	
	@Test
	void idleFilesCountTowardsTheSizeOnlyIfTheyAreKept() {
		CacheExpiryPolicy policy = CacheExpiryPolicy.builder().maxIdleDays(30).maxSize(10).build();
		List<CacheExpiryPolicy.CachedFile> files = List.of(
			new CacheExpiryPolicy.CachedFile("idle", 100, daysAgo(60), null),
			new CacheExpiryPolicy.CachedFile("older", 10, daysAgo(5), daysAgo(2)),
			new CacheExpiryPolicy.CachedFile("newer", 10, daysAgo(5), daysAgo(1))
		);
		assertEquals(List.of("idle", "older"), paths(policy.select(files, NOW)));
	}
	
	@Test
	void anUnlimitedPolicyDeletesNothing() {
		CacheExpiryPolicy policy = CacheExpiryPolicy.builder().maxIdleDays(0).maxSize(0).build();
		assertFalse(policy.limited());
		assertEquals(List.of(), policy.select(List.of(new CacheExpiryPolicy.CachedFile("old", 10, daysAgo(1000), null)), NOW));
	}
	
	@Test
	void builderValidatesAndDefaultsToADryRun() {
		CacheExpiryPolicy defaults = CacheExpiryPolicy.builder().build();
		assertTrue(defaults.dryRun());
		assertEquals(Duration.ofDays(CacheExpiryPolicy.DEFAULT_MAX_IDLE_DAYS), defaults.maxIdle());
		assertEquals(0, defaults.maxSize());
		assertTrue(defaults.limited());
		assertThrows(IllegalArgumentException.class, () -> CacheExpiryPolicy.builder().maxIdleDays(-1));
		assertThrows(IllegalArgumentException.class, () -> CacheExpiryPolicy.builder().maxIdleDays(CacheExpiryPolicy.MAX_IDLE_DAYS + 1));
		assertThrows(IllegalArgumentException.class, () -> CacheExpiryPolicy.builder().maxSize(-1));
		assertThrows(IllegalArgumentException.class, () -> new CacheExpiryPolicy(Duration.ofHours(1), 0, true));
	}
}
