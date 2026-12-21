package net.luis.artifactory.dto;

import org.jspecify.annotations.Nullable;

/**
 * The custom request body of one event type of a webhook.<br>
 *
 * @param event The event type the body is sent for
 * @param template The body as any json object or list. Its texts can have placeholders like {@code {{repository}}},
 *                 a text that is only one placeholder is replaced by the value with its json type
 */
public record WebhookPayload(
	@Nullable String event,
	@Nullable Object template
) {}
