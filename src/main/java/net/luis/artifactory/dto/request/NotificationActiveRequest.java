package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * @param active Whether the notification sends mails
 */
public record NotificationActiveRequest(
	@Nullable Boolean active
) {}
