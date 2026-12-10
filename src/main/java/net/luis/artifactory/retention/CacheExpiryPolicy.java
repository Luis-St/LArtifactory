package net.luis.artifactory.retention;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Which cached files of a remote repository the job {@code remote-cache-expiry} deletes.<br>
 * <p>
 *     The last use of a file is its last access (a download, a {@code HEAD}, a revalidation answered with {@code 304 Not Modified} or a serve that counts as no download),
 *     or the time it was cached if that is later (a file that was never accessed, or that was fetched again).
 *     A file not used for the maximum idle time is deleted. With a maximum cache size the least recently used of the remaining files are deleted
 *     until the remaining files fit into it. A deleted file is fetched from the upstream again on the next request.
 * </p>
 *
 * @param maxIdle How long a file may stay unused, null for no limit
 * @param maxSize The size in bytes the cached files of the repository should fit into, 0 for no limit
 * @param dryRun Whether the job only reports what it would delete
 */
public record CacheExpiryPolicy(@Nullable Duration maxIdle, long maxSize, boolean dryRun) {

	public static final long DEFAULT_MAX_IDLE_DAYS = 30;
	public static final long MAX_IDLE_DAYS = 36500;

	public CacheExpiryPolicy {
		if (maxIdle != null && (maxIdle.toDays() < 1 || maxIdle.toDays() > MAX_IDLE_DAYS)) {
			throw new IllegalArgumentException("The maximum idle time of a cached file must be between 1 and " + MAX_IDLE_DAYS + " days");
		}
		if (maxSize < 0) {
			throw new IllegalArgumentException("The maximum cache size must not be negative");
		}
	}

	@NonNull
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Whether the policy can delete anything, false if neither the idle time nor the size is limited.<br>
	 */
	public boolean limited() {
		return this.maxIdle != null || this.maxSize > 0;
	}

	/**
	 * Selects the cached files of one repository that are deleted.<br>
	 *
	 * @param files The cached files of the repository that may expire
	 * @param now The time the idle time is measured against
	 * @return The files to delete, least recently used first
	 */
	@NonNull
	public List<CachedFile> select(@NonNull Collection<CachedFile> files, @NonNull Instant now) {
		Objects.requireNonNull(files, "Files must not be null");
		Objects.requireNonNull(now, "Now must not be null");
		List<CachedFile> sorted = files.stream().sorted(Comparator.comparing(CachedFile::lastUsed).thenComparing(CachedFile::path)).toList();
		Set<CachedFile> selected = new LinkedHashSet<>();
		long remaining = 0;
		Instant threshold = this.maxIdle == null ? null : now.minus(this.maxIdle);
		for (CachedFile file : sorted) {
			if (threshold != null && file.lastUsed().isBefore(threshold)) {
				selected.add(file);
			} else {
				remaining += file.size();
			}
		}
		if (this.maxSize > 0) {
			for (CachedFile file : sorted) {
				if (remaining <= this.maxSize) {
					break;
				}
				if (selected.add(file)) {
					remaining -= file.size();
				}
			}
		}
		return List.copyOf(selected);
	}

	/**
	 * A cached file of a remote repository.<br>
	 *
	 * @param path The path of the file in the repository
	 * @param size The size in bytes
	 * @param cachedAt When the file was cached
	 * @param lastAccessedAt When the file was accessed last, null if it was never accessed
	 */
	public record CachedFile(@NonNull String path, long size, @NonNull Instant cachedAt, @Nullable Instant lastAccessedAt) {

		public CachedFile {
			Objects.requireNonNull(path, "Path must not be null");
			Objects.requireNonNull(cachedAt, "Cache time must not be null");
		}

		/**
		 * The last access, or the time the file was cached if it was never accessed or cached again after its last access.<br>
		 */
		@NonNull
		public Instant lastUsed() {
			return this.lastAccessedAt == null || this.lastAccessedAt.isBefore(this.cachedAt) ? this.cachedAt : this.lastAccessedAt;
		}
	}

	public static final class Builder {

		private Duration maxIdle = Duration.ofDays(DEFAULT_MAX_IDLE_DAYS);
		private long maxSize;
		private boolean dryRun = true;

		private Builder() {}

		/**
		 * The days a cached file may stay unused, {@value #DEFAULT_MAX_IDLE_DAYS} by default, 0 for no limit.<br>
		 */
		@NonNull
		public Builder maxIdleDays(long days) {
			if (days < 0 || days > MAX_IDLE_DAYS) {
				throw new IllegalArgumentException("The maximum idle time of a cached file must be between 0 and " + MAX_IDLE_DAYS + " days");
			}
			this.maxIdle = days == 0 ? null : Duration.ofDays(days);
			return this;
		}

		/**
		 * The size in bytes the cached files should fit into, 0 (the default) for no limit.<br>
		 */
		@NonNull
		public Builder maxSize(long bytes) {
			if (bytes < 0) {
				throw new IllegalArgumentException("The maximum cache size must not be negative");
			}
			this.maxSize = bytes;
			return this;
		}

		/**
		 * Whether the job only reports what it would delete, true by default because deleting is destructive.<br>
		 */
		@NonNull
		public Builder dryRun(boolean dryRun) {
			this.dryRun = dryRun;
			return this;
		}

		@NonNull
		public CacheExpiryPolicy build() {
			return new CacheExpiryPolicy(this.maxIdle, this.maxSize, this.dryRun);
		}
	}
}
