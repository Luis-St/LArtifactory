package net.luis.artifactory.scheduler;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

/**
 * A repository a job per repository is switched on for.<br>
 *
 * @param id The id of the repository
 * @param name The name of the repository
 * @param type The id of the type of the repository, e.g. {@code npm}
 * @param dryRun Whether the job only reports what it would do in the repository, null if the job has no dry run
 */
public record JobRepository(
	@NonNull String id,
	@NonNull String name,
	@NonNull String type,
	@Nullable Boolean dryRun
) {}
