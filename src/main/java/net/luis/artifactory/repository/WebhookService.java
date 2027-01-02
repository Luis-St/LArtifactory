package net.luis.artifactory.repository;

import net.luis.artifactory.auth.CredentialCipher;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.database.entity.WebhookDeliveryEntity;
import net.luis.artifactory.database.entity.WebhookEntity;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.ProxySelector;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static net.luis.artifactory.database.Tables.*;

/**
 * Stores webhook subscriptions and delivers events to them.<br>
 * <p>
 *     Deliveries happen asynchronously on a small bounded thread pool so a slow or unreachable target never blocks the
 *     request that triggered the event. Each delivery is retried a few times and its final result is recorded. The
 *     payload is signed with HMAC-SHA256 when the webhook has a secret.<br>
 * </p>
 */
public class WebhookService {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(WebhookService.class);
	private static final long CACHE_TTL_MILLIS = 30_000;
	private static final int MAX_ATTEMPTS = 3;
	private static final int MAX_DELIVERIES_PER_WEBHOOK = 100;
	private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
	private static final int DELIVERY_THREADS = 4;
	private static final int QUEUE_CAPACITY = 2000;
	
	//region Event types
	public static final String ARTIFACT_PUBLISHED = "artifact.published";
	public static final String ARTIFACT_DELETED = "artifact.deleted";
	public static final String PACKAGE_DELETED = "package.deleted";
	public static final String PACKAGE_PROMOTED = "package.promoted";
	public static final String PACKAGE_TAGGED = "package.tagged";
	public static final String REPOSITORY_CREATED = "repository.created";
	public static final String REPOSITORY_DELETED = "repository.deleted";
	public static final String INTEGRITY_PROBLEM = "integrity.problem";
	public static final String VULNERABILITY_FOUND = "vulnerability.found";
	public static final String PING = "ping";
	public static final List<String> EVENTS = List.of(ARTIFACT_PUBLISHED, ARTIFACT_DELETED, PACKAGE_DELETED, PACKAGE_PROMOTED, PACKAGE_TAGGED, REPOSITORY_CREATED, REPOSITORY_DELETED, INTEGRITY_PROBLEM, VULNERABILITY_FOUND);
	//endregion
	
	private final SqlDatabase database;
	private final RepositoryLookup repositories;
	private final CredentialCipher credentials;
	private final HttpClient httpClient;
	private final ExecutorService executor;
	
	private final List<Consumer<WebhookEvent>> listeners = new CopyOnWriteArrayList<>();
	private volatile List<WebhookEntity> activeCache = List.of();
	private volatile long cacheExpiry;
	
	public WebhookService(@NonNull SqlDatabase database, @NonNull RepositoryLookup repositories, @NonNull CredentialCipher credentials) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.repositories = Objects.requireNonNull(repositories, "Repository lookup must not be null");
		this.credentials = Objects.requireNonNull(credentials, "Credential cipher must not be null");
		this.httpClient = HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(5))
			.proxy(ProxySelector.getDefault())
			.followRedirects(HttpClient.Redirect.NEVER)
			.build();
		// A fixed pool: a ThreadPoolExecutor only starts threads above its core size once the queue is full, so a core size of 1
		// would deliver sequentially and one unreachable target would delay every other webhook
		this.executor = new ThreadPoolExecutor(DELIVERY_THREADS, DELIVERY_THREADS, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(QUEUE_CAPACITY), runnable -> {
			Thread thread = new Thread(runnable, "webhook-delivery");
			thread.setDaemon(true);
			return thread;
		}, (_, _) -> LOGGER.warn("Webhook delivery queue is full ({} pending), an event was dropped", QUEUE_CAPACITY));
	}
	
	private static boolean subscribed(@Nullable String events, @NonNull String event) {
		if (events == null || events.isBlank()) {
			return true;
		}
		for (String entry : events.split("[,\\s]+")) {
			if (entry.strip().equalsIgnoreCase(event)) {
				return true;
			}
		}
		return false;
	}
	
	@NonNull
	private static String sign(@NonNull String secret, byte @NonNull [] payload) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			return HexFormat.of().formatHex(mac.doFinal(payload));
		} catch (Exception e) {
			throw new IllegalStateException("Failed to sign webhook payload", e);
		}
	}
	
	@Nullable
	private static String truncate(@Nullable String value) {
		if (value == null) {
			return null;
		}
		return value.length() > 1024 ? value.substring(0, 1024) : value;
	}
	
	//region CRUD
	@NonNull
	public List<WebhookEntity> list(@Nullable String repository) throws SqlException {
		var query = this.database.from(WEBHOOKS).select();
		if (repository != null && !repository.isBlank()) {
			query = query.where(Sql.equalTo(WEBHOOK_REPOSITORY, repository));
		}
		return query.orderBy(WEBHOOK_CREATED_AT.ascending()).fetch();
	}
	
	@Nullable
	public WebhookEntity get(@NonNull String id) throws SqlException {
		return this.database.from(WEBHOOKS).select().where(Sql.equalTo(WEBHOOK_ID, id)).fetchOneOrNull();
	}
	//endregion
	
	/**
	 * Encrypts the signing secrets that are still stored as plain text, those stored before the encryption was introduced and those of a restored backup.<br>
	 *
	 * @return The number of secrets that were encrypted
	 */
	public int sealCredentials() throws SqlException {
		int sealed = 0;
		for (WebhookEntity webhook : this.database.from(WEBHOOKS).select().fetch()) {
			if (!this.credentials.isSealed(webhook.secret())) {
				this.database.from(WEBHOOKS).update().set(WEBHOOK_SECRET, this.credentials.seal(webhook.secret())).where(Sql.equalTo(WEBHOOK_ID, webhook.id())).execute();
				sealed++;
			}
		}
		this.invalidate();
		return sealed;
	}
	
	@NonNull
	public WebhookEntity create(@Nullable String repository, @NonNull String url, @Nullable String secret, @Nullable String events, boolean active, @Nullable String createdBy, WebhookPayloads.@NonNull Stored payloads) throws SqlException {
		WebhookEntity webhook = new WebhookEntity(UUID.randomUUID().toString(), repository, url, this.credentials.seal(secret), events, active, Instant.now(), createdBy, payloads.templates(), payloads.paths());
		this.database.from(WEBHOOKS).insert(webhook).execute();
		this.invalidate();
		return webhook;
	}
	
	/**
	 * Updates the given fields of a webhook, null fields are kept.<br>
	 *
	 * @param repository The repository the webhook is scoped to, an empty string removes the scope
	 * @param secret The signing secret, an empty string removes it
	 * @param payloads The custom payloads and paths, replaces all of them
	 */
	public void update(@NonNull String id, @Nullable String url, @Nullable String events, @Nullable Boolean active, @Nullable String repository, @Nullable String secret, WebhookPayloads.@Nullable Stored payloads) throws SqlException {
		if (repository != null) {
			this.database.from(WEBHOOKS).update().set(WEBHOOK_REPOSITORY, repository.isEmpty() ? null : repository).where(Sql.equalTo(WEBHOOK_ID, id)).execute();
		}
		if (secret != null) {
			this.database.from(WEBHOOKS).update().set(WEBHOOK_SECRET, secret.isEmpty() ? null : this.credentials.seal(secret)).where(Sql.equalTo(WEBHOOK_ID, id)).execute();
		}
		if (url != null) {
			this.database.from(WEBHOOKS).update().set(WEBHOOK_URL, url).where(Sql.equalTo(WEBHOOK_ID, id)).execute();
		}
		if (events != null) {
			this.database.from(WEBHOOKS).update().set(WEBHOOK_EVENTS, events.isBlank() ? null : events).where(Sql.equalTo(WEBHOOK_ID, id)).execute();
		}
		if (payloads != null) {
			this.database.from(WEBHOOKS).update().set(WEBHOOK_PAYLOADS, payloads.templates()).where(Sql.equalTo(WEBHOOK_ID, id)).execute();
			this.database.from(WEBHOOKS).update().set(WEBHOOK_PATHS, payloads.paths()).where(Sql.equalTo(WEBHOOK_ID, id)).execute();
		}
		if (active != null) {
			this.database.from(WEBHOOKS).update().set(WEBHOOK_ACTIVE, active).where(Sql.equalTo(WEBHOOK_ID, id)).execute();
		}
		this.invalidate();
	}
	
	public int delete(@NonNull String id) throws SqlException {
		this.database.from(WEBHOOK_DELIVERIES).delete().where(Sql.equalTo(DELIVERY_WEBHOOK, id)).execute();
		int removed = this.database.from(WEBHOOKS).delete().where(Sql.equalTo(WEBHOOK_ID, id)).execute();
		this.invalidate();
		return removed;
	}
	
	@NonNull
	public List<WebhookDeliveryEntity> deliveries(@NonNull String webhookId, int limit) throws SqlException {
		List<WebhookDeliveryEntity> ordered = new ArrayList<>(this.database.from(WEBHOOK_DELIVERIES).select()
			.where(Sql.equalTo(DELIVERY_WEBHOOK, webhookId))
			.orderBy(DELIVERY_CREATED_AT.ascending())
			.fetch());
		Collections.reverse(ordered);
		return ordered.stream().limit(Math.max(1, limit)).toList();
	}
	
	//region Dispatch
	private void invalidate() {
		this.cacheExpiry = 0;
	}
	
	@NonNull
	private List<WebhookEntity> activeWebhooks() throws SqlException {
		if (System.currentTimeMillis() < this.cacheExpiry) {
			return this.activeCache;
		}
		List<WebhookEntity> active = this.database.from(WEBHOOKS).select().where(Sql.equalTo(WEBHOOK_ACTIVE, true)).fetch();
		this.activeCache = active;
		this.cacheExpiry = System.currentTimeMillis() + CACHE_TTL_MILLIS;
		return active;
	}
	
	/**
	 * Calls the listener with every event on the thread that dispatches it, whether a webhook receives it or not. The listener must not block.<br>
	 */
	public void onEvent(@NonNull Consumer<WebhookEvent> listener) {
		this.listeners.add(Objects.requireNonNull(listener, "Listener must not be null"));
	}
	
	/**
	 * Adds the name and the type of the repository to an event that only has its id.<br>
	 */
	@NonNull
	private WebhookEvent located(@NonNull WebhookEvent event) {
		if (event.repositoryId() == null || event.repository() != null) {
			return event;
		}
		try {
			return event.at(this.repositories.byId(event.repositoryId()));
		} catch (Exception e) {
			LOGGER.warn("Failed to look up the repository {} of event {}", event.repositoryId(), event.type(), e);
			return event;
		}
	}
	
	/**
	 * Dispatches an event to every matching active webhook and to the listeners. Never throws: any failure is logged and swallowed so the
	 * triggering request is unaffected.<br>
	 */
	public void dispatch(@NonNull WebhookEvent dispatched) {
		WebhookEvent event = this.located(dispatched);
		for (Consumer<WebhookEvent> listener : this.listeners) {
			try {
				listener.accept(event);
			} catch (Exception e) {
				LOGGER.warn("A listener failed for event {} of repository {}", event.type(), event.reference(), e);
			}
		}
		try {
			Instant timestamp = Instant.now();
			for (WebhookEntity webhook : this.activeWebhooks()) {
				boolean repositoryMatches = webhook.repository() == null || webhook.repository().equals(event.repositoryId());
				if (repositoryMatches && subscribed(webhook.events(), event.type())) {
					byte[] payload = WebhookPayloads.render(webhook.payloads(), event, timestamp).getBytes(StandardCharsets.UTF_8);
					this.executor.submit(() -> this.deliverWithRetries(webhook, event.type(), event.reference(), payload));
				}
			}
		} catch (Exception e) {
			LOGGER.warn("Failed to dispatch webhook event {} for repository {}", event.type(), event.reference(), e);
		}
	}
	
	private void deliverWithRetries(@NonNull WebhookEntity webhook, @NonNull String event, @Nullable String repository, byte @NonNull [] payload) {
		int statusCode = 0;
		String error = null;
		// Every attempt of one delivery carries the same id, so a receiver can recognize a retry of a delivery it already processed
		String deliveryId = UUID.randomUUID().toString();
		for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
			try {
				HttpResponse<Void> response = this.send(webhook, event, deliveryId, payload, false);
				statusCode = response.statusCode();
				if (statusCode >= 200 && statusCode < 300) {
					this.recordDelivery(webhook.id(), event, repository, true, statusCode, null);
					return;
				}
				error = "HTTP " + statusCode;
			} catch (Exception e) {
				error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
			}
			if (attempt < MAX_ATTEMPTS) {
				try {
					Thread.sleep(1000L * attempt);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					break;
				}
			}
		}
		this.recordDelivery(webhook.id(), event, repository, false, statusCode, error);
	}
	
	@NonNull
	private HttpResponse<Void> send(@NonNull WebhookEntity webhook, @NonNull String event, @NonNull String deliveryId, byte @NonNull [] payload, boolean test) throws Exception {
		HttpRequest.Builder builder = HttpRequest.newBuilder()
			.uri(URI.create(WebhookPayloads.url(webhook.url(), webhook.paths(), event)))
			.timeout(REQUEST_TIMEOUT)
			.header("Content-Type", "application/json")
			.header("User-Agent", "LArtifactory-Webhook")
			.header("X-LArtifactory-Event", event)
			.header("X-LArtifactory-Delivery", deliveryId)
			.POST(HttpRequest.BodyPublishers.ofByteArray(payload));
		if (test) {
			builder.header("X-LArtifactory-Test", "true");
		}
		String secret = this.credentials.open(webhook.secret());
		if (secret != null && !secret.isBlank()) {
			builder.header("X-LArtifactory-Signature", "sha256=" + sign(secret, payload));
		}
		return this.httpClient.send(builder.build(), HttpResponse.BodyHandlers.discarding());
	}
	
	private void recordDelivery(@NonNull String webhookId, @NonNull String event, @Nullable String repository, boolean success, long statusCode, @Nullable String error) {
		try {
			WebhookDeliveryEntity delivery = new WebhookDeliveryEntity(UUID.randomUUID().toString(), webhookId, event, repository, success, statusCode, truncate(error), Instant.now());
			this.database.from(WEBHOOK_DELIVERIES).insert(delivery).execute();
			this.prune(webhookId);
		} catch (Exception e) {
			LOGGER.warn("Failed to record webhook delivery for {}", webhookId, e);
		}
	}
	
	private void prune(@NonNull String webhookId) throws SqlException {
		List<WebhookDeliveryEntity> all = this.database.from(WEBHOOK_DELIVERIES).select()
			.where(Sql.equalTo(DELIVERY_WEBHOOK, webhookId))
			.orderBy(DELIVERY_CREATED_AT.ascending())
			.fetch();
		int excess = all.size() - MAX_DELIVERIES_PER_WEBHOOK;
		for (int i = 0; i < excess; i++) {
			this.database.from(WEBHOOK_DELIVERIES).delete().where(Sql.equalTo(DELIVERY_ID, all.get(i).id())).execute();
		}
	}
	
	/**
	 * Sends a synchronous test delivery (one attempt) to a webhook and records and returns the result.<br>
	 *
	 * @param event The event type to send with sample values and the payload the webhook has for it, null for a {@code ping}
	 * @throws IllegalArgumentException If the event type is unknown
	 */
	@NonNull
	public WebhookDeliveryEntity test(@NonNull WebhookEntity webhook, @Nullable String event) throws SqlException {
		RepositoryEntity repository = webhook.repository() == null ? null : this.repositories.byId(webhook.repository());
		WebhookEvent sample = event == null ? WebhookEvent.of(PING, repository, null) : WebhookPayloads.sample(event, repository);
		byte[] payload = WebhookPayloads.render(webhook.payloads(), sample, Instant.now()).getBytes(StandardCharsets.UTF_8);
		boolean success = false;
		long statusCode = 0;
		String error = null;
		try {
			HttpResponse<Void> response = this.send(webhook, sample.type(), UUID.randomUUID().toString(), payload, true);
			statusCode = response.statusCode();
			success = statusCode >= 200 && statusCode < 300;
			if (!success) {
				error = "HTTP " + statusCode;
			}
		} catch (Exception e) {
			error = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
		}
		WebhookDeliveryEntity delivery = new WebhookDeliveryEntity(UUID.randomUUID().toString(), webhook.id(), sample.type(), sample.reference(), success, statusCode, truncate(error), Instant.now());
		try {
			this.database.from(WEBHOOK_DELIVERIES).insert(delivery).execute();
			this.prune(webhook.id());
		} catch (Exception e) {
			LOGGER.warn("Failed to record webhook test delivery for {}", webhook.id(), e);
		}
		return delivery;
	}
	//endregion
	
	public void close() {
		this.executor.shutdown();
		try {
			if (!this.executor.awaitTermination(5, TimeUnit.SECONDS)) {
				this.executor.shutdownNow();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			this.executor.shutdownNow();
		}
	}
}
