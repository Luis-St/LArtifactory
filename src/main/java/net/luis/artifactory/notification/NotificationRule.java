package net.luis.artifactory.notification;

import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.entity.MailNotificationEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.dto.NotificationEvent;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.vulnerability.Severity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.*;

/**
 * What a mail notification reacts to: its events with their conditions, its repositories and whether it includes the changes of its user.<br>
 *
 * @param username The user that gets the mails
 * @param events The events by type
 * @param repositories The ids of the repositories the events are limited to, together with the types, null for all
 * @param types The types whose repositories are all included
 * @param ownChanges Whether changes of the user itself are included
 */
record NotificationRule(@NonNull String username, @NonNull Map<String, NotificationEvent> events, @Nullable List<String> repositories, @NonNull List<String> types, boolean ownChanges) {
	
	private static final Set<String> KINDS = Set.of("missing", "size", "digest");
	private static final Set<String> MODES = Set.of("copy", "move");
	private static final Set<String> REPOSITORY_EVENTS = Set.of(WebhookService.REPOSITORY_CREATED, WebhookService.REPOSITORY_DELETED);
	
	@NonNull
	static NotificationRule of(@NonNull MailNotificationEntity entity) {
		Map<String, NotificationEvent> events = new LinkedHashMap<>();
		eventsOf(entity).forEach(event -> events.put(event.event(), event));
		return new NotificationRule(entity.username(), events, entity.allRepositories() ? null : entity.repositoryList(), entity.repositoryTypeList(), entity.ownChanges());
	}
	
	@NonNull
	static List<NotificationEvent> eventsOf(@NonNull MailNotificationEntity entity) {
		return List.of(Json.MAPPER.readValue(entity.events(), NotificationEvent[].class));
	}
	
	/**
	 * Validates the conditions of an event and returns it without the conditions that restrict nothing.<br>
	 *
	 * @throws IllegalArgumentException If a condition is invalid or does not belong to the event type
	 */
	@NonNull
	static NotificationEvent validate(@NonNull NotificationEvent event) {
		boolean aboutRepository = REPOSITORY_EVENTS.contains(event.event());
		String pattern = AccessPattern.validate(event.pattern());
		requireApplicable(event, "pattern", !pattern.isEmpty(), !aboutRepository);
		requireApplicable(event, "minSeverity", event.minSeverity() != null, WebhookService.VULNERABILITY_FOUND.equals(event.event()));
		requireApplicable(event, "kinds", event.kinds() != null, WebhookService.INTEGRITY_PROBLEM.equals(event.event()));
		requireApplicable(event, "types", event.types() != null, aboutRepository);
		requireApplicable(event, "mode", event.mode() != null, WebhookService.PACKAGE_PROMOTED.equals(event.event()));
		if (event.minSeverity() != null && Arrays.stream(Severity.values()).noneMatch(severity -> severity.id().equals(event.minSeverity()))) {
			throw new IllegalArgumentException("Unknown severity '" + event.minSeverity() + "'");
		}
		if (event.mode() != null && !MODES.contains(event.mode())) {
			throw new IllegalArgumentException("mode must be copy or move");
		}
		List<String> kinds = choices("kinds", event.kinds(), KINDS::contains);
		List<String> types = choices("types", event.types(), type -> RepositoryType.byId(type) != null);
		return new NotificationEvent(event.event(), pattern.isEmpty() ? null : pattern, event.minSeverity(), kinds, types, event.mode());
	}
	
	private static void requireApplicable(@NonNull NotificationEvent event, @NonNull String condition, boolean set, boolean applicable) {
		if (set && !applicable) {
			throw new IllegalArgumentException("The event " + event.event() + " has no condition " + condition);
		}
	}
	
	@Nullable
	private static List<String> choices(@NonNull String condition, @Nullable List<String> values, java.util.function.@NonNull Predicate<String> known) {
		if (values == null) {
			return null;
		}
		if (values.isEmpty()) {
			throw new IllegalArgumentException(condition + " must have at least one entry, or be null for all");
		}
		for (String value : values) {
			if (value == null || !known.test(value)) {
				throw new IllegalArgumentException("Unknown entry '" + value + "' in " + condition);
			}
		}
		return values.stream().distinct().toList();
	}
	
	/**
	 * Whether the notification reacts to the event, without the permissions of its user.<br>
	 *
	 * @param actor The user that caused the event, null if unknown
	 * @param repository The repository of the event, null if it does not exist any more
	 */
	boolean matches(@NonNull WebhookEvent event, @Nullable String actor, @Nullable RepositoryEntity repository) {
		NotificationEvent conditions = this.events.get(event.type());
		if (conditions == null || !this.ownChanges && this.username.equals(actor)) {
			return false;
		}
		if (!this.covers(event, repository)) {
			return false;
		}
		if (conditions.pattern() != null) {
			// A pattern selects content exactly like a grant with it
			if (repository == null || !visible(RepositoryAccess.restrictedTo(repository, conditions.pattern()), event)) {
				return false;
			}
		}
		if (conditions.minSeverity() != null && Severity.byId(text(event.values(), "severity")).rank() < Severity.byId(conditions.minSeverity()).rank()) {
			return false;
		}
		if (conditions.mode() != null && !conditions.mode().equals(text(event.values(), "mode"))) {
			return false;
		}
		if (conditions.kinds() != null && (event.details() == null || !conditions.kinds().contains(text(event.details(), "kind")))) {
			return false;
		}
		return conditions.types() == null || conditions.types().contains(text(event.values(), "type"));
	}
	
	private boolean covers(@NonNull WebhookEvent event, @Nullable RepositoryEntity repository) {
		if (this.repositories == null || this.repositories.contains(event.repositoryId())) {
			return true;
		}
		// The event of a created or deleted repository carries its type, a deleted one can not be looked up any more
		String type = REPOSITORY_EVENTS.contains(event.type()) ? text(event.values(), "type") : repository == null ? null : repository.type();
		if (type != null && this.types.contains(type)) {
			return true;
		}
		// A new repository can not be among the chosen ones yet, only chosen types say which new ones are wanted
		return this.types.isEmpty() && WebhookService.REPOSITORY_CREATED.equals(event.type());
	}
	
	/**
	 * Whether the access includes reading what the event is about, a grant can be limited to some packages or paths.<br>
	 *
	 * @param access The access to the repository of the event, null if the repository does not exist any more
	 */
	static boolean visible(@Nullable RepositoryAccess access, @NonNull WebhookEvent event) {
		if (access == null) {
			return false;
		}
		String target = event.target();
		if (access.allows(AccessLevel.READ) || target == null) {
			return access.allows(AccessLevel.READ);
		}
		String packageName = event.packageName();
		if (packageName == null) {
			packageName = text(event.values(), "package");
		}
		if (packageName == null && event.details() != null) {
			packageName = text(event.details(), "package");
		}
		boolean pathBased = AccessPattern.pathBased(access.type());
		if (packageName != null) {
			if (target.startsWith(packageName + "@")) {
				return access.allowsVersion(AccessLevel.READ, packageName, target.substring(packageName.length() + 1));
			}
			if (!pathBased || target.equals(packageName)) {
				return access.allowsPackage(AccessLevel.READ, packageName);
			}
		}
		if (!pathBased) {
			return false;
		}
		return target.endsWith("/") ? access.allowsBelow(AccessLevel.READ, target) : access.allows(AccessLevel.READ, target);
	}
	
	@Nullable
	static String text(@NonNull ObjectNode node, @NonNull String name) {
		JsonNode value = node.get(name);
		return value == null || value.isNull() ? null : value.asString();
	}
}
