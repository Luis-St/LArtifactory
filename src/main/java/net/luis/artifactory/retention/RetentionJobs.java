package net.luis.artifactory.retention;

import net.luis.artifactory.Services;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.repository.AuditService;
import net.luis.artifactory.repository.WebhookEvent;
import net.luis.artifactory.repository.WebhookService;
import net.luis.artifactory.scheduler.JobContext;
import net.luis.artifactory.scheduler.JobScheduler;
import org.jspecify.annotations.NonNull;

import java.util.Objects;

/**
 * The retention jobs, which delete content of repositories by rules configured per repository.<br>
 * All of them are disabled for every repository by default and start as a dry run, because deleting is destructive.<br>
 */
public final class RetentionJobs {

	private RetentionJobs() {}

	/**
	 * Registers the retention jobs, they run in the order of their names when they are due at the same time.<br>
	 */
	public static void register(@NonNull Services services) {
		Objects.requireNonNull(services, "Services must not be null");
		services.scheduler().register(OciUntaggedCleanupJob.definition(services));
		services.scheduler().register(RemoteCacheExpiryJob.definition(services));
		services.scheduler().register(VersionRetentionJob.definition(services));
	}

	/**
	 * Shortens a digest for a summary, e.g. {@code sha256:0123456789ab}.<br>
	 */
	@NonNull
	static String shortDigest(@NonNull String digest) {
		int colon = digest.indexOf(':');
		return digest.length() > colon + 13 ? digest.substring(0, colon + 13) : digest;
	}

	/**
	 * The detail of the audit log entry of a deletion of a job, e.g. {@code deleted by the job version-retention, started by admin}.<br>
	 *
	 * @param action What happened, e.g. {@code deleted}
	 */
	@NonNull
	static String detail(@NonNull String action, @NonNull String job, @NonNull JobContext context) {
		return action + " by the job " + job + (JobScheduler.SCHEDULE_TRIGGER.equals(context.trigger()) ? "" : ", started by " + context.trigger());
	}

	/**
	 * Notes in the summary that a repository was skipped because its settings do not form a valid policy, e.g. a stored keep pattern that is no longer valid.<br>
	 * Only that repository is skipped, the job continues with the others.<br>
	 */
	static void skipped(@NonNull RetentionSummary summary, @NonNull RepositoryEntity repository, @NonNull IllegalArgumentException error) {
		summary.note("Skipped " + repository.reference() + ", its settings are invalid: " + error.getMessage());
	}
	
	/**
	 * Records the deletion of a package version in the audit log and notifies the webhooks once the transaction was committed,
	 * like a deletion through {@code DELETE /api/repositories/{type}/{name}/packages}.<br>
	 *
	 * @param target The deleted version, {@code package@version}
	 */
	static void announce(@NonNull Services services, @NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String target, @NonNull String job, @NonNull JobContext context) {
		String detail = detail("deleted", job, context);
		work.afterCommit(() -> {
			services.audit().record(null, AuditService.PACKAGE_DELETE, repository.reference(), target, null, detail);
			int separator = target.lastIndexOf('@');
			services.webhooks().dispatch(WebhookEvent.of(WebhookService.PACKAGE_DELETED, repository, target)
				.with("package", target.substring(0, separator)).with("version", target.substring(separator + 1)));
		});
	}
}
