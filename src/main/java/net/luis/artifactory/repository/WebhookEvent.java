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
 * @param packageName The package of a file, only used to decide who may see the event and never part of a payload, null if there is none
 * @param values Further values that only a custom payload can include, e.g. the actor, so the standard payload stays what receivers know
 */
public record WebhookEvent(
	@NonNull String type,
	@Nullable String repository,
	@Nullable String target,
	@Nullable ObjectNode details,
	@Nullable String packageName,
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
		return new WebhookEvent(type, repository, target, details, null, Json.object());
	}
	
	/**
	 * Returns the event with the package of the file it is about.<br>
	 */
	@NonNull
	public WebhookEvent about(@Nullable String packageName) {
		return new WebhookEvent(this.type, this.repository, this.target, this.details, packageName, this.values);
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
