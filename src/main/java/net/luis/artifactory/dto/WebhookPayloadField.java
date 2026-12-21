package net.luis.artifactory.dto;

import org.jspecify.annotations.Nullable;

/**
 * A field of a custom webhook payload.<br>
 *
 * @param name The name in the json body, dots nest it into objects ({@code client_payload.version})
 * @param value The text of the field with placeholders like {@code {{repository}}}, a value that is only one placeholder keeps the json type of what it stands for
 */
public record WebhookPayloadField(
	@Nullable String name,
	@Nullable String value
) {}
