package net.luis.artifactory.repository;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DownloadCounterTest {
	
	@Test
	void downloadsOfOneFileAreSummedUp() {
		DownloadCounter counter = new DownloadCounter();
		Instant first = Instant.parse("2026-11-01T10:00:00Z");
		Instant last = Instant.parse("2026-11-01T11:00:00Z");
		counter.record("repo", "a.txt", last);
		counter.record("repo", "a.txt", first);
		counter.record("repo", "b.txt", first);
		counter.record("other", "a.txt", first);
		Map<DownloadStatisticsService.Key, DownloadStats> drained = counter.drain();
		assertEquals(3, drained.size());
		assertEquals(new DownloadStats(2, last), drained.get(new DownloadStatisticsService.Key("repo", "a.txt")), "the latest download wins regardless of the order");
		assertEquals(0, counter.size(), "drained downloads are removed");
		assertTrue(counter.drain().isEmpty());
	}
	
	@Test
	void restoredDownloadsAreKeptForTheNextDrain() {
		DownloadCounter counter = new DownloadCounter();
		Instant at = Instant.parse("2026-11-01T10:00:00Z");
		counter.record("repo", "a.txt", at);
		Map<DownloadStatisticsService.Key, DownloadStats> drained = counter.drain();
		counter.record("repo", "a.txt", at.plusSeconds(1));
		counter.restore(drained);
		assertEquals(new DownloadStats(2, at.plusSeconds(1)), counter.drain().get(new DownloadStatisticsService.Key("repo", "a.txt")));
	}
	
	@Test
	void statisticsAddUp() {
		Instant at = Instant.parse("2026-11-01T10:00:00Z");
		assertEquals(new DownloadStats(3, at), new DownloadStats(1, at).plus(new DownloadStats(2, null)));
		assertEquals(new DownloadStats(1, at), DownloadStats.NONE.plus(new DownloadStats(1, at)));
		assertEquals(DownloadStats.NONE, DownloadStats.NONE.plus(DownloadStats.NONE));
	}
}
