package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;

import java.util.List;

/**
 * An event type with the values a custom payload of it can include.<br>
 */
public record WebhookEventResponse(
	@NonNull String event,
	@NonNull List<WebhookEventValue> values
) {
	
	/**
	 * A value a custom payload can include.<br>
	 *
	 * @param name The name of the placeholder
	 * @param description What the value is
	 * @param standard Whether the standard payload has a field with this value
	 * @param sample An example of the value as json
	 */
	public record WebhookEventValue(
		@NonNull String name,
		@NonNull String description,
		boolean standard,
		@NonNull String sample
	) {}
}
