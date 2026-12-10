package net.luis.artifactory.retention;

import net.luis.artifactory.Services;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.scheduler.JobContext;
import net.luis.artifactory.scheduler.JobDefinition;
import net.luis.artifactory.settings.RepositoryScope;
import net.luis.artifactory.settings.Setting;
import org.jspecify.annotations.NonNull;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * The job {@code remote-cache-expiry}, it deletes cached files of remote repositories that were not requested for a while
 * or that exceed the maximum cache size, see {@link CacheExpiryPolicy}.<br>
 * <p>
 *     A cached file is a copy of the upstream, so a deleted file is fetched again on its next request.
 *     The deletion fires no webhook, like caching a file fires none, because the content of the upstream did not change, but every deleted file is recorded in the audit log.
 *     A cached package version whose last file was deleted is removed together with the tags pointing to it, so the package lists only show what is cached.
 *     Most metadata documents of a remote repository (packuments, version lists, indexes) are stored apart from the files and follow their time to live, they are not touched.
 *     The few metadata documents cached as files, e.g. a {@code maven-metadata.xml} of a Maven remote repository, can expire like any cached file,
 *     which only loses the stale copy that would be served while the upstream does not answer.
 * </p>
 * <p>
 *     The {@code dists/} indexes of a Debian remote repository are never deleted by the job, the repository drops them itself once the upstream published a new release,
 *     and without them the pool files would be streamed without caching until the index was requested again.
 * </p>
 */
public final class RemoteCacheExpiryJob {

	public static final String NAME = "remote-cache-expiry";
	public static final String LABEL = "Remote cache expiry";
	public static final RepositoryScope SCOPE = RepositoryScope.of(RepositoryClass.REMOTE);
	public static final Setting<Boolean> DRY_RUN = Setting.flag("jobs." + NAME + ".dry-run", LABEL, "Dry run",
		"Only report in the job summary which cached files would be deleted, nothing is deleted", true);
	public static final Setting<Long> MAX_IDLE = Setting.number("jobs." + NAME + ".max-idle", LABEL, "Maximum idle time",
		"Days since the last request served from the cache (or since it was cached, if it was never requested) after which a cached file is deleted, 0 for no limit",
		CacheExpiryPolicy.DEFAULT_MAX_IDLE_DAYS, 0, CacheExpiryPolicy.MAX_IDLE_DAYS, "days");
	public static final Setting<Long> MAX_SIZE = Setting.number("jobs." + NAME + ".max-size", LABEL, "Maximum cache size",
		"The least recently used cached files are deleted until the cache fits into this size, 0 for no limit", 0L, 0, Long.MAX_VALUE, "bytes");

	private RemoteCacheExpiryJob() {}

	@NonNull
	public static JobDefinition definition(@NonNull Services services) {
		Objects.requireNonNull(services, "Services must not be null");
		return JobDefinition.builder(NAME, LABEL, context -> run(services, context))
			.description("Deletes the cached files of remote repositories that were not requested for the maximum idle time, and the least recently used ones "
				+ "beyond the maximum cache size, they are fetched again on the next request. Enabled per repository, it starts as a dry run")
			.interval(Duration.ofDays(1))
			.perRepository(false, DRY_RUN, MAX_IDLE, MAX_SIZE)
			.appliesTo(SCOPE)
			.build();
	}

	/**
	 * Whether a cached file may expire, the indexes of a Debian remote repository are managed by the repository itself.<br>
	 */
	static boolean mayExpire(@NonNull RepositoryEntity repository, @NonNull FileEntity file) {
		return !(RepositoryType.DEBIAN.id().equals(repository.type()) && file.path().startsWith("dists/"));
	}

	@NonNull
	static String run(@NonNull Services services, @NonNull JobContext context) throws Exception {
		// The downloads and accesses recorded in memory decide as well, a file served seconds ago must not count as idle
		services.downloads().flush();
		RetentionSummary summary = new RetentionSummary("cached files");
		for (RepositoryEntity repository : context.repositories()) {
			if (context.cancelled()) {
				break;
			}
			// Defense in depth, the scope of the job only contains remote repositories, a local or virtual repository has no cache
			if (context.classOf(repository) != RepositoryClass.REMOTE) {
				continue;
			}
			CacheExpiryPolicy policy;
			try {
				policy = CacheExpiryPolicy.builder()
					.maxIdleDays(Objects.requireNonNullElse(context.repositorySetting(repository.name(), MAX_IDLE), CacheExpiryPolicy.DEFAULT_MAX_IDLE_DAYS))
					.maxSize(Objects.requireNonNullElse(context.repositorySetting(repository.name(), MAX_SIZE), 0L))
					.dryRun(!Boolean.FALSE.equals(context.repositorySetting(repository.name(), DRY_RUN)))
					.build();
			} catch (IllegalArgumentException e) {
				RetentionJobs.skipped(summary, repository, e);
				continue;
			}
			summary.repository(repository.name(), policy.dryRun());
			if (policy.limited()) {
				expire(services, context, repository, policy, summary);
			}
		}
		return summary.toString();
	}

	private static void expire(@NonNull Services services, @NonNull JobContext context, @NonNull RepositoryEntity repository, @NonNull CacheExpiryPolicy policy, @NonNull RetentionSummary summary) throws Exception {
		String name = repository.name();
		List<FileEntity> files = services.artifacts().list(name, "").stream().filter(file -> mayExpire(repository, file)).toList();
		// The downloads recorded before the accesses were tracked count as well, an access of a file since then is always also in the accesses
		Map<DownloadStatisticsService.Key, DownloadStats> statistics = services.downloads().files(files);
		Map<String, Instant> accesses = services.downloads().accesses(name, files.stream().map(FileEntity::path).toList());
		Map<String, FileEntity> byPath = new HashMap<>();
		List<CacheExpiryPolicy.CachedFile> cached = new ArrayList<>();
		for (FileEntity file : files) {
			DownloadStats stats = statistics.get(new DownloadStatisticsService.Key(name, file.path()));
			Instant downloaded = stats == null ? null : stats.lastDownloadedAt();
			Instant accessed = accesses.get(file.path());
			Instant lastAccess = downloaded == null ? accessed : accessed == null || downloaded.isAfter(accessed) ? downloaded : accessed;
			byPath.put(file.path(), file);
			cached.add(new CacheExpiryPolicy.CachedFile(file.path(), file.size(), file.createdAt(), lastAccess));
		}
		String detail = RetentionJobs.detail("expired from the cache", NAME, context);
		for (CacheExpiryPolicy.CachedFile file : policy.select(cached, Instant.now())) {
			if (context.cancelled()) {
				break;
			}
			if (!policy.dryRun() && !delete(services, repository, byPath.get(file.path()), detail)) {
				continue;
			}
			summary.deleted(name, file.path(), file.size());
		}
	}

	/**
	 * Deletes a cached file, and its package version with the tags pointing to it once the version has no cached file left.<br>
	 *
	 * @return Whether the file was deleted, false if it is gone or was cached again since it was selected
	 */
	private static boolean delete(@NonNull Services services, @NonNull RepositoryEntity repository, @NonNull FileEntity selected, @NonNull String detail) throws Exception {
		String name = repository.name();
		return services.artifacts().transaction(work -> {
			FileEntity current = services.artifacts().get(work, name, selected.path());
			if (current == null || !current.createdAt().equals(selected.createdAt()) || !services.artifacts().deleteCached(work, name, selected.path())) {
				return false;
			}
			String packageName = current.packageName();
			String version = current.version();
			// The version is locked before it is checked, so no tag can be set on it while it is deleted
			if (packageName != null && version != null && services.packages().lockVersion(work, name, packageName, version) != null
				&& services.artifacts().listByVersion(work, name, packageName, version).isEmpty()) {
				services.packages().delete(work, name, packageName, version);
				for (Map.Entry<String, String> tag : services.packages().tags(work, name, packageName).entrySet()) {
					if (tag.getValue().equals(version)) {
						services.packages().deleteTag(work, name, packageName, tag.getKey());
					}
				}
			}
			work.afterCommit(() -> services.audit().record(null, AuditService.ARTIFACT_DELETE, name, selected.path(), null, detail));
			return true;
		});
	}
}
