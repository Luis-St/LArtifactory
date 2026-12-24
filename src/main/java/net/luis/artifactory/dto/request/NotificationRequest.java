package net.luis.artifactory.dto.request;

import net.luis.artifactory.dto.NotificationEvent;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * @param name The name shown in the list
 * @param active Whether mails are sent, null for yes
 * @param events The events to get a mail about with their conditions, at least one
 * @param repositories The repositories the events are limited to, null for every repository the user can read
 * @param ownChanges Whether changes of the user itself are mailed as well, null for no
 */
public record NotificationRequest(
	@Nullable String name,
	@Nullable Boolean active,
	@Nullable List<NotificationEvent> events,
	@Nullable List<String> repositories,
	@Nullable Boolean ownChanges
) {}
