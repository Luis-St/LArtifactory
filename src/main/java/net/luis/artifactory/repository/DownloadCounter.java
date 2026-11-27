package net.luis.artifactory.repository;

import org.jspecify.annotations.NonNull;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sums up downloads in memory until they are written, so a download costs no database write.<br>
 * The number of entries is bounded by the number of stored files, only files that exist are served and counted.<br>
 */
final class DownloadCounter {
	
	private final ConcurrentHashMap<DownloadStatisticsService.Key, DownloadStats> pending = new ConcurrentHashMap<>();
	
	DownloadCounter() {}
	
	void record(@NonNull String repository, @NonNull String path, @NonNull Instant at) {
		this.pending.merge(new DownloadStatisticsService.Key(repository, path), new DownloadStats(1, at), DownloadStats::plus);
	}
	
	/**
	 * Removes and returns the counted downloads, a download counted meanwhile is kept for the next drain.<br>
	 */
	@NonNull
	Map<DownloadStatisticsService.Key, DownloadStats> drain() {
		Map<DownloadStatisticsService.Key, DownloadStats> drained = new HashMap<>();
		for (DownloadStatisticsService.Key key : new ArrayList<>(this.pending.keySet())) {
			DownloadStats stats = this.pending.remove(key);
			if (stats != null) {
				drained.put(key, stats);
			}
		}
		return drained;
	}
	
	/**
	 * Adds drained downloads back, e.g. after writing them failed, so no download is lost.<br>
	 */
	void restore(@NonNull Map<DownloadStatisticsService.Key, DownloadStats> drained) {
		drained.forEach((key, stats) -> this.pending.merge(key, stats, DownloadStats::plus));
	}
	
	int size() {
		return this.pending.size();
	}
}
