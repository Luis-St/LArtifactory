package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.WebhookEntity;
import net.luis.artifactory.dto.WebhookPayload;
import net.luis.artifactory.repository.WebhookPayloads;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * A webhook, the secret is never returned (only whether one is configured).<br>
 */
public record WebhookResponse(
	@NonNull String id,
	@Nullable String repository,
	@NonNull String url,
	boolean hasSecret,
	@NonNull List<String> events,
	boolean active,
	@NonNull Instant createdAt,
	@Nullable String createdBy,
	@NonNull List<WebhookPayload> payloads
) {
	
	@NonNull
	public static WebhookResponse of(@NonNull WebhookEntity entity, @Nullable String repository) {
		List<String> events = entity.events() == null || entity.events().isBlank()
			? List.of()
			: List.of(entity.events().split("[,\\s]+"));
		return new WebhookResponse(
			entity.id(),
			repository,
			entity.url(),
			entity.secret() != null && !entity.secret().isBlank(),
			events,
			entity.active(),
			entity.createdAt(),
			entity.createdBy(),
			WebhookPayloads.deserialize(new WebhookPayloads.Stored(entity.payloads(), entity.paths()))
		);
	}
}
