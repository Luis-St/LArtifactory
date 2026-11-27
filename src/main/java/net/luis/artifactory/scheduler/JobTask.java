package net.luis.artifactory.scheduler;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

/**
 * The work of a scheduled job.<br>
 */
@FunctionalInterface
public interface JobTask {
	
	/**
	 * Runs the job once, an exception marks the run as failed.<br>
	 *
	 * @return A short summary of what the run did, shown to administrators, null if there is nothing to report
	 */
	@Nullable
	String run(@NonNull JobContext context) throws Exception;
}
