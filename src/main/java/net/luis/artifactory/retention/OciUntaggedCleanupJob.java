package net.luis.artifactory.retention;

import net.luis.artifactory.Services;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.handler.format.OciHandler;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.scheduler.JobContext;
import net.luis.artifactory.scheduler.JobDefinition;
import net.luis.artifactory.scheduler.JobScheduler;
import net.luis.artifactory.settings.RepositoryScope;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.locks.Lock;

/**
 * The job {@code oci-untagged-cleanup}, it deletes the manifests of local OCI repositories that no tag points to, see {@link OciCleanupPolicy}.<br>
 * <p>
 *     The manifests of a repository are read, selected and deleted while the reference lock of the repository is held,
 *     so a manifest push, an upload or a promotion that could tag a manifest waits until the cleanup of the repository is done.
 *     Right after deleting manifests the job runs the blob garbage collection of the repository, so the layers only the deleted manifests referenced
 *     are freed in the same run and not only by the next maintenance run. The collection deletes every unreferenced blob older than {@link #BLOB_MIN_AGE},
 *     its count in the summary can therefore include blobs that earlier deletions or aborted pushes left over.
 * </p>
 */
public final class OciUntaggedCleanupJob {

	public static final String NAME = "oci-untagged-cleanup";
	public static final String LABEL = "OCI untagged manifest cleanup";
	public static final RepositoryScope SCOPE = RepositoryScope.of(RepositoryClass.LOCAL).types(RepositoryType.OCI);
	public static final Setting<Boolean> DRY_RUN = Setting.flag(JobScheduler.dryRunKey(NAME), LABEL, "Dry run",
		"Only report in the job summary which manifests would be deleted, nothing is deleted", true);
	public static final Setting<Long> MIN_AGE = Setting.number("jobs." + NAME + ".min-age", LABEL, "Minimum age",
		"Days since its push after which a manifest that no tag points to is deleted, younger manifests may belong to a push in progress",
		OciCleanupPolicy.DEFAULT_MIN_AGE_DAYS, 1, OciCleanupPolicy.MAX_MIN_AGE_DAYS, "days");
	/**
	 * The minimum age of a blob the garbage collection after a cleanup deletes, the same as the one of the maintenance job.<br>
	 */
	public static final Duration BLOB_MIN_AGE = Duration.ofHours(24);
	private static final Logger LOGGER = LoggerFactory.getLogger(OciUntaggedCleanupJob.class);

	private OciUntaggedCleanupJob() {}

	@NonNull
	public static JobDefinition definition(@NonNull Services services) {
		Objects.requireNonNull(services, "Services must not be null");
		return JobDefinition.builder(NAME, LABEL, context -> run(services, context))
			.description("Deletes image manifests that no tag points to once they are older than the minimum age and frees their layers. "
				+ "It starts as a dry run that only reports, and keeps the manifests that belong to a tagged image, such as its platform images, signatures and attestations")
			.interval(Duration.ofDays(1))
			.perRepository(false, DRY_RUN, MIN_AGE)
			.appliesTo(SCOPE)
			.build();
	}

	@NonNull
	static String run(@NonNull Services services, @NonNull JobContext context) throws Exception {
		RetentionSummary summary = new RetentionSummary("untagged manifests");
		int blobs = 0;
		for (RepositoryEntity repository : context.repositories()) {
			if (context.cancelled()) {
				break;
			}
			// Defense in depth, the scope of the job only contains local OCI repositories
			if (context.classOf(repository) != RepositoryClass.LOCAL || !RepositoryType.OCI.id().equals(repository.type())) {
				continue;
			}
			OciCleanupPolicy policy;
			try {
				policy = OciCleanupPolicy.builder()
					.minAgeDays(Objects.requireNonNullElse(context.repositorySetting(repository.id(), MIN_AGE), OciCleanupPolicy.DEFAULT_MIN_AGE_DAYS))
					.dryRun(!Boolean.FALSE.equals(context.repositorySetting(repository.id(), DRY_RUN)))
					.build();
			} catch (IllegalArgumentException e) {
				RetentionJobs.skipped(summary, repository, e);
				continue;
			}
			summary.repository(repository.reference(), policy.dryRun());
			blobs += clean(services, context, repository, policy, summary);
		}
		if (blobs > 0) {
			// The garbage collection deletes every unreferenced blob older than a day, also blobs left over by earlier deletions or aborted pushes
			summary.note("The blob garbage collection of the cleaned repositories deleted " + blobs + " unreferenced blobs older than " + BLOB_MIN_AGE.toHours() + " hours");
		}
		return summary.toString();
	}
	
	/**
	 * Cleans one repository while its reference lock is held.<br>
	 *
	 * @return The number of blobs the garbage collection freed afterwards
	 */
	private static int clean(@NonNull Services services, @NonNull JobContext context, @NonNull RepositoryEntity repository, @NonNull OciCleanupPolicy policy, @NonNull RetentionSummary summary) throws Exception {
		String name = repository.id();
		Instant now = Instant.now();
		int removed = 0;
		Lock lock = OciHandler.referenceLock(name);
		lock.lock();
		try {
			List<String> images = services.packages().packageNames(name);
			Map<String, List<PackageVersionEntity>> versions = services.packages().versions(name, images);
			Map<String, Map<String, String>> tags = services.packages().tags(name, images);
			for (String image : images) {
				if (context.cancelled()) {
					break;
				}
				Map<String, FileEntity> files = new HashMap<>();
				for (FileEntity file : services.artifacts().listByPackage(name, image)) {
					if (file.version() != null && file.version().startsWith("sha256:") && file.path().equals(OciHandler.manifestPath(image, file.version()))) {
						files.put(file.version(), file);
					}
				}
				List<OciCleanupPolicy.Manifest> manifests = new ArrayList<>();
				for (PackageVersionEntity version : versions.getOrDefault(image, List.of())) {
					manifests.add(manifest(services, image, version, files.get(version.version())));
				}
				for (OciCleanupPolicy.Manifest manifest : policy.select(manifests, tags.getOrDefault(image, Map.of()), now)) {
					String target = image + "@" + manifest.digest();
					if (!policy.dryRun() && !delete(services, context, repository, image, manifest.digest(), target)) {
						continue;
					}
					removed++;
					summary.deleted(repository.reference(), image + "@" + RetentionJobs.shortDigest(manifest.digest()), manifest.size());
				}
			}
			return !policy.dryRun() && removed > 0 ? OciHandler.collectGarbage(services, repository, BLOB_MIN_AGE) : 0;
		} finally {
			lock.unlock();
		}
	}

	/**
	 * Describes a stored manifest, the manifests an index lists are read from its content.<br>
	 */
	private static OciCleanupPolicy.@NonNull Manifest manifest(@NonNull Services services, @NonNull String image, @NonNull PackageVersionEntity version, @Nullable FileEntity file) {
		JsonNode metadata;
		Instant pushedAt = version.createdAt();
		try {
			if (!version.version().startsWith("sha256:")) {
				throw new IllegalArgumentException("not a digest");
			}
			metadata = Json.parseObject(version.metadata());
		} catch (RuntimeException e) {
			// A version that is no digest or whose metadata can not be read is kept, its references are unknown
			return new OciCleanupPolicy.Manifest(version.version(), pushedAt, file == null ? 0 : file.size(), List.of(), null, false);
		}
		String pushed = Json.text(metadata, OciHandler.PUSHED_AT);
		if (pushed != null) {
			try {
				Instant parsed = Instant.parse(pushed);
				pushedAt = parsed.isAfter(pushedAt) ? parsed : pushedAt;
			} catch (java.time.format.DateTimeParseException e) {
				// The creation time of the version is used
			}
		}
		String subject = Json.text(metadata, "subject");
		long size = file == null ? metadata.path("size").asLong(0) : file.size();
		List<String> children = List.of();
		boolean readable = true;
		if (OciHandler.isIndex(Json.text(metadata, "mediaType"))) {
			if (file == null) {
				readable = false;
			} else {
				try (InputStream input = services.artifacts().blobStore().open(file.sha256())) {
					children = OciHandler.indexedManifests(Json.parse(input.readAllBytes()));
				} catch (Exception e) {
					// The manifests the index lists are unknown, so the index and with it every manifest it could list is kept
					LOGGER.warn("Failed to read the index {} of {}, keeping it: {}", version.version(), image, e.getMessage());
					readable = false;
				}
			}
		}
		return new OciCleanupPolicy.Manifest(version.version(), pushedAt, size, children, subject, readable);
	}

	/**
	 * Deletes a manifest like the delete of the registry api, with the audit log entry and the webhook of a deleted package version.<br>
	 *
	 * @return Whether the manifest was deleted, false if it was gone already or a tag points to it now
	 */
	private static boolean delete(@NonNull Services services, @NonNull JobContext context, @NonNull RepositoryEntity repository, @NonNull String image, @NonNull String digest,
								  @NonNull String target) throws Exception {
		String name = repository.id();
		return services.artifacts().transaction(work -> {
			// The reference lock keeps pushes out, and the version is locked for update before the tags are read, so no tag can be set on it while it is deleted
			if (services.packages().lockVersion(work, name, image, digest) == null || services.packages().tags(work, name, image).containsValue(digest)) {
				return false;
			}
			boolean removed = services.packages().delete(work, name, image, digest);
			removed |= services.artifacts().delete(work, name, OciHandler.manifestPath(image, digest));
			if (removed) {
				RetentionJobs.announce(services, work, repository, target, NAME, context);
			}
			return removed;
		});
	}
}
