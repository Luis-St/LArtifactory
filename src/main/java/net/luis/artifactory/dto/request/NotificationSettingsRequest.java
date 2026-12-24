package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * @param events The event types to get a mail about, null or empty for none
 * @param repositories The repositories the events are limited to, null for every repository the user can read
 * @param ownChanges Whether changes of the user itself are mailed as well, null for no
 */
public record NotificationSettingsRequest(
	@Nullable List<String> events,
	@Nullable List<String> repositories,
	@Nullable Boolean ownChanges
) {}
