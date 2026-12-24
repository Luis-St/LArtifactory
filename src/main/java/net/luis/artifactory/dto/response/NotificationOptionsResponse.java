package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * @param events The event types the permissions of the user allow
 * @param email The verified email address the mails are sent to, null if none is set and no mail is sent
 * @param mailAvailable Whether the server can send mails
 */
public record NotificationOptionsResponse(
	@NonNull List<String> events,
	@Nullable String email,
	boolean mailAvailable
) {}
