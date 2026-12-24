package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Arrays;
import java.util.List;

/**
 * A mail notification of a user, a user can have several.<br>
 *
 * @param id Unique id of the notification
 * @param username The user that gets the mails
 * @param name The name the user gave it
 * @param active Whether mails are sent
 * @param events The events with their conditions as a json list of {@link net.luis.artifactory.dto.NotificationEvent}
 * @param repositories Comma separated list of the repositories the events are limited to, null for every repository the user can read
 * @param ownChanges Whether the user also gets a mail about changes it made itself
 * @param createdAt When the notification was created
 */
public record MailNotificationEntity(
	@NonNull String id,
	@NonNull String username,
	@NonNull String name,
	boolean active,
	@NonNull String events,
	@Nullable String repositories,
	boolean ownChanges,
	@NonNull Instant createdAt
) {
	
	@Nullable
	public List<String> repositoryList() {
		return this.repositories == null ? null : Arrays.stream(this.repositories.split(",")).filter(entry -> !entry.isBlank()).toList();
	}
}
