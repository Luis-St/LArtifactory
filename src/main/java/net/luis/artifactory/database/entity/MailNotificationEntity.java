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
 * @param repositories Comma separated list of the ids of the repositories the events are limited to, together with the types, every repository the user can read if both are null
 * @param ownChanges Whether the user also gets a mail about changes it made itself
 * @param createdAt When the notification was created
 * @param description What the notification is for, null if the user gave none
 * @param repositoryTypes Comma separated list of the types whose repositories are all included, also those created later, null for none
 */
public record MailNotificationEntity(
	@NonNull String id,
	@NonNull String username,
	@NonNull String name,
	boolean active,
	@NonNull String events,
	@Nullable String repositories,
	boolean ownChanges,
	@NonNull Instant createdAt,
	@Nullable String description,
	@Nullable String repositoryTypes
) {
	
	@NonNull
	private static List<String> split(@Nullable String value) {
		return value == null ? List.of() : Arrays.stream(value.split(",")).filter(entry -> !entry.isBlank()).toList();
	}
	
	/**
	 * Whether the events of every repository the user can read are included.<br>
	 */
	public boolean allRepositories() {
		return this.repositories == null && this.repositoryTypes == null;
	}
	
	@NonNull
	public List<String> repositoryList() {
		return split(this.repositories);
	}
	
	@NonNull
	public List<String> repositoryTypeList() {
		return split(this.repositoryTypes);
	}
}
