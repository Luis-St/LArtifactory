package net.luis.artifactory.handler.format;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class PoolIndexCacheTest {

	private static Map<String, String> index(int files) {
		Map<String, String> index = new HashMap<>();
		for (int i = 0; i < files; i++) {
			index.put("pool/main/p/pkg" + i + ".deb", "hash" + i);
		}
		return index;
	}

	@Test
	void manySmallIndexesAreAllKept() {
		// An install reads a dozen indexes, a limit by their number parsed them again on every pool download
		PoolIndexCache<String> cache = new PoolIndexCache<>(1000);
		for (int i = 0; i < 12; i++) {
			cache.put("index" + i, index(50));
		}
		assertEquals(12, cache.size());
		assertEquals(600, cache.entries());
		for (int i = 0; i < 12; i++) {
			assertNotNull(cache.get("index" + i), "index" + i);
		}
	}

	@Test
	void theLeastRecentlyUsedIndexesAreDroppedOnceTheFilesExceedTheLimit() {
		PoolIndexCache<String> cache = new PoolIndexCache<>(100);
		cache.put("a", index(40));
		cache.put("b", index(40));
		assertNotNull(cache.get("a"), "a becomes the most recently used index");
		cache.put("c", index(40));
		assertNull(cache.get("b"), "the least recently used index is dropped");
		assertNotNull(cache.get("a"));
		assertNotNull(cache.get("c"));
		assertEquals(80, cache.entries());
	}

	@Test
	void anIndexLargerThanTheLimitIsKeptAlone() {
		PoolIndexCache<String> cache = new PoolIndexCache<>(100);
		cache.put("a", index(40));
		cache.put("large", index(150));
		assertEquals(1, cache.size());
		assertNotNull(cache.get("large"), "the index just parsed is always kept");
		assertEquals(150, cache.entries());
	}

	@Test
	void replacingAnIndexCountsItsFilesOnce() {
		PoolIndexCache<String> cache = new PoolIndexCache<>(100);
		cache.put("a", index(40));
		cache.put("a", index(60));
		assertEquals(1, cache.size());
		assertEquals(60, cache.entries());
	}

	@Test
	void everyCompressionOfAnIndexHasTheSameKey() {
		DebianIndex.Entry plain = new DebianIndex.Entry("main/binary-amd64/Packages", 100, "a".repeat(64), null);
		DebianIndex.Entry gzip = new DebianIndex.Entry("main/binary-amd64/Packages.gz", 40, "b".repeat(64), null);
		DebianIndex.Entry xz = new DebianIndex.Entry("main/binary-amd64/Packages.xz", 30, "c".repeat(64), null);
		String key = PoolIndexCache.key("deb-remote", List.of(xz, gzip, plain));
		assertEquals("deb-remote\0" + "a".repeat(64), key, "the uncompressed index names the key, whichever compression is cached");
		assertEquals(key, PoolIndexCache.key("deb-remote", List.of(plain, gzip, xz)));
		assertNotEquals(key, PoolIndexCache.key("other-remote", List.of(xz, gzip, plain)), "the indexes of two repositories are kept apart");
	}
}
