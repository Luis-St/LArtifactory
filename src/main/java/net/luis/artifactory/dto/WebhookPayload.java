package net.luis.artifactory.dto;

import org.jspecify.annotations.Nullable;

/**
 * What a webhook sends differently for one event type.<br>
 *
 * @param event The event type
 * @param path A path that is appended to the url of the webhook for this event, null for the url itself
 * @param template The request body as any json object or list, null for the default one. Its texts can have placeholders like {@code {{repository}}},
 *                 a text that is only one placeholder is replaced by the value with its json type.
 *                 An object {@code {"$each": "vulnerabilities", "$item": ...}} becomes a list with the item for every entry, which is {@code {{item}}} inside of it
 */
public record WebhookPayload(
	@Nullable String event,
	@Nullable String path,
	@Nullable Object template
) {}
