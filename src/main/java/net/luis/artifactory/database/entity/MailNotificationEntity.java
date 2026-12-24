package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.List;

/**
 * The events a user gets a mail about, users without a row get none.<br>
 *
 * @param username The user this row belongs to
 * @param events Comma separated list of event types, empty for none
 * @param repositories Comma separated list of the repositories the events are limited to, null for every repository the user can read
 * @param ownChanges Whether the user also gets a mail about changes it made itself
 */
public record MailNotificationEntity(
	@NonNull String username,
	@NonNull String events,
	@Nullable String repositories,
	boolean ownChanges
) {
	
	@NonNull
	public static MailNotificationEntity empty(@NonNull String username) {
		return new MailNotificationEntity(username, "", null, false);
	}
	
	@NonNull
	private static List<String> split(@NonNull String value) {
		return Arrays.stream(value.split(",")).filter(entry -> !entry.isBlank()).toList();
	}
	
	@NonNull
	public List<String> eventList() {
		return split(this.events);
	}
	
	@Nullable
	public List<String> repositoryList() {
		return this.repositories == null ? null : split(this.repositories);
	}
}
