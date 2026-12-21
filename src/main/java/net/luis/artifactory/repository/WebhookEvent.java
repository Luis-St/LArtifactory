package net.luis.artifactory.repository;

import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

import java.util.Objects;

/**
 * An event that is delivered to the webhooks.<br>
 *
 * @param type The event type, one of {@link WebhookService#EVENTS} or {@link WebhookService#PING}
 * @param repository The repository the event relates to, null if not repository scoped
 * @param target What the event is about, e.g. the path of a file or {@code package@version}
 * @param details The details that are part of the standard payload, null if the event has none
 * @param values Further values that only a custom payload can include, e.g. the actor, so the standard payload stays what receivers know
 */
public record WebhookEvent(
	@NonNull String type,
	@Nullable String repository,
	@Nullable String target,
	@Nullable ObjectNode details,
	@NonNull ObjectNode values
) {
	
	public WebhookEvent {
		Objects.requireNonNull(type, "Type must not be null");
		Objects.requireNonNull(values, "Values must not be null");
	}
	
	@NonNull
	public static WebhookEvent of(@NonNull String type, @Nullable String repository, @Nullable String target) {
		return of(type, repository, target, null);
	}
	
	@NonNull
	public static WebhookEvent of(@NonNull String type, @Nullable String repository, @Nullable String target, @Nullable ObjectNode details) {
		return new WebhookEvent(type, repository, target, details, Json.object());
	}
	
	/**
	 * Adds a value a custom payload can include.<br>
	 */
	@NonNull
	public WebhookEvent with(@NonNull String name, @Nullable String value) {
		this.values.put(name, value);
		return this;
	}
	
	/**
	 * Adds a number a custom payload can include.<br>
	 */
	@NonNull
	public WebhookEvent with(@NonNull String name, long value) {
		this.values.put(name, value);
		return this;
	}
}
