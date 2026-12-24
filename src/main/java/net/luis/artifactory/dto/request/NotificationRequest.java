package net.luis.artifactory.dto.request;

import net.luis.artifactory.dto.NotificationEvent;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * @param name The name shown in the list
 * @param description What the notification is for, null or blank for none
 * @param active Whether mails are sent, null for yes
 * @param events The events to get a mail about with their conditions, at least one
 * @param repositories The repositories the events are limited to, together with the types, every repository the user can read if both are null
 * @param repositoryTypes The types whose repositories are all included, also those created later
 * @param ownChanges Whether changes of the user itself are mailed as well, null for no
 */
public record NotificationRequest(
	@Nullable String name,
	@Nullable String description,
	@Nullable Boolean active,
	@Nullable List<NotificationEvent> events,
	@Nullable List<String> repositories,
	@Nullable List<String> repositoryTypes,
	@Nullable Boolean ownChanges
) {}
