package net.luis.artifactory.repository;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * The downloads of a file, or summed up of the files of a version or a package.<br>
 *
 * @param count The number of downloads
 * @param lastDownloadedAt When a file was downloaded last, null if it was never downloaded
 */
public record DownloadStats(long count, @Nullable Instant lastDownloadedAt) {
	
	public static final DownloadStats NONE = new DownloadStats(0, null);
	
	/**
	 * Adds the downloads of another file.<br>
	 */
	@NonNull
	public DownloadStats plus(@NonNull DownloadStats other) {
		Instant last = this.lastDownloadedAt == null ? other.lastDownloadedAt
			: other.lastDownloadedAt == null || this.lastDownloadedAt.isAfter(other.lastDownloadedAt) ? this.lastDownloadedAt : other.lastDownloadedAt;
		return new DownloadStats(this.count + other.count, last);
	}
}
