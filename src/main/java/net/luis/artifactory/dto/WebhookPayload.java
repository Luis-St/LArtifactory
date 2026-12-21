package net.luis.artifactory.dto;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * The custom request body of one event type of a webhook.<br>
 *
 * @param event The event type the payload is sent for
 * @param fields The fields of the json body in their order, empty for the standard payload
 */
public record WebhookPayload(
	@Nullable String event,
	@Nullable List<WebhookPayloadField> fields
) {}
