package net.luis.artifactory.dto;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * An event of a mail notification with the conditions it has to meet, null for a condition that is not set.<br>
 *
 * @param event The event type
 * @param pattern The packages or paths the event has to be about, in the syntax of the grants, not for the events of repositories
 * @param minSeverity The lowest severity of new vulnerabilities, only for {@code vulnerability.found}
 * @param kinds The kinds of a problem, {@code missing}, {@code size} or {@code digest}, only for {@code integrity.problem}
 * @param types The types of a repository, only for {@code repository.created} and {@code repository.deleted}
 * @param mode How a version was promoted, {@code copy} or {@code move}, only for {@code package.promoted}
 */
public record NotificationEvent(
	@NonNull String event,
	@Nullable String pattern,
	@Nullable String minSeverity,
	@Nullable List<String> kinds,
	@Nullable List<String> types,
	@Nullable String mode
) {
	
	@NonNull
	public static NotificationEvent of(@NonNull String event) {
		return new NotificationEvent(event, null, null, null, null, null);
	}
}
