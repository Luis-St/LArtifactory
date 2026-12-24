package net.luis.artifactory.dto.response;

import net.luis.artifactory.dto.NotificationEvent;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * A mail notification of the caller.<br>
 *
 * @param events The events the permissions of the user still allow, with their conditions
 * @param description What the notification is for, null if there is none
 * @param repositories The single repositories the events are limited to that the user can still read, null for every repository the user can read
 * @param repositoryTypes The types whose repositories are all included, also those created later, null for every repository the user can read
 */
public record NotificationResponse(
	@NonNull String id,
	@NonNull String name,
	@Nullable String description,
	boolean active,
	@NonNull List<NotificationEvent> events,
	@Nullable List<String> repositories,
	@Nullable List<String> repositoryTypes,
	boolean ownChanges,
	@NonNull Instant createdAt
) {}
