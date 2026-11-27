package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.JobRunEntity;
import net.luis.artifactory.scheduler.JobScheduler;
import net.luis.artifactory.scheduler.JobStatus;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A scheduled job with its schedule and its last run.<br>
 *
 * @param enabledSetting The instance setting that enables the job, changed with {@code PATCH /api/settings}
 * @param intervalSetting The instance setting with the interval in minutes
 * @param perRepository Whether the job is enabled and configured per repository in the repository settings
 * @param runningSince When the current run started, null if the job is not running
 * @param nextRunAt When the job runs next, null if it is disabled or running
 * @param lastRun The last completed run, null if the job never ran
 */
public record JobResponse(
	@NonNull String name,
	@NonNull String label,
	@NonNull String description,
	boolean enabled,
	long intervalMinutes,
	@NonNull String enabledSetting,
	@NonNull String intervalSetting,
	boolean perRepository,
	@Nullable Instant runningSince,
	@Nullable Instant nextRunAt,
	@Nullable Run lastRun
) {
	
	@NonNull
	public static JobResponse of(@NonNull JobStatus status) {
		String name = status.job().name();
		JobRunEntity run = status.lastRun();
		return new JobResponse(name, status.job().label(), status.job().description(), status.enabled(), status.intervalMinutes(), JobScheduler.enabledKey(name), JobScheduler.intervalKey(name),
			status.job().perRepository(), status.runningSince(), status.nextRunAt(),
			run == null ? null : new Run(run.startedAt(), run.finishedAt(), run.success(), run.summary(), run.error(), run.trigger()));
	}
	
	/**
	 * @param trigger {@code schedule} or the name of the administrator that started the run
	 */
	public record Run(
		@NonNull Instant startedAt,
		@NonNull Instant finishedAt,
		boolean success,
		@Nullable String summary,
		@Nullable String error,
		@NonNull String trigger
	) {}
}
