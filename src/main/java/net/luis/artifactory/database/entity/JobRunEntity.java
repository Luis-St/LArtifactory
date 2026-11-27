package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * The last run of a scheduled job, every job keeps one row that each run replaces.<br>
 *
 * @param job The name of the job
 * @param startedAt When the run started
 * @param finishedAt When the run ended
 * @param success Whether the run completed without an error
 * @param summary What the run did, null if the job reported nothing
 * @param error The error the run failed with, null for a successful run
 * @param trigger What started the run, {@code schedule} or the name of the administrator that started it
 */
public record JobRunEntity(
	@NonNull String job,
	@NonNull Instant startedAt,
	@NonNull Instant finishedAt,
	boolean success,
	@Nullable String summary,
	@Nullable String error,
	@NonNull String trigger
) {}
