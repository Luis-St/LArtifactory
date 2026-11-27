package net.luis.artifactory.scheduler;

import net.luis.artifactory.database.entity.JobRunEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * The state of a registered job at one point in time.<br>
 *
 * @param job The definition of the job
 * @param enabled Whether the job runs in its interval
 * @param intervalMinutes The current interval
 * @param runningSince When the current run started, null if the job is not running
 * @param nextRunAt When the job runs next, null if it is disabled or running
 * @param lastRun The last completed run, null if the job never ran
 */
public record JobStatus(
	@NonNull JobDefinition job,
	boolean enabled,
	long intervalMinutes,
	@Nullable Instant runningSince,
	@Nullable Instant nextRunAt,
	@Nullable JobRunEntity lastRun
) {}
