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
 * @param repositories The repositories the events are limited to that the user can still read, null for every repository the user can read
 */
public record NotificationResponse(
	@NonNull String id,
	@NonNull String name,
	boolean active,
	@NonNull List<NotificationEvent> events,
	@Nullable List<String> repositories,
	boolean ownChanges,
	@NonNull Instant createdAt
) {}
