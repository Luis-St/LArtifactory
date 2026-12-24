package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * @param availableEvents The event types the user can choose with its current permissions
 * @param events The chosen event types
 * @param repositories The repositories the events are limited to, null for every repository the user can read
 * @param ownChanges Whether changes of the user itself are mailed as well
 * @param email The verified email address the mails are sent to, null if none is set and no mail is sent
 * @param mailAvailable Whether the server can send mails
 */
public record NotificationSettingsResponse(
	@NonNull List<String> availableEvents,
	@NonNull List<String> events,
	@Nullable List<String> repositories,
	boolean ownChanges,
	@Nullable String email,
	boolean mailAvailable
) {}
