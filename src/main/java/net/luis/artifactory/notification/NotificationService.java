package net.luis.artifactory.notification;

import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.dto.NotificationEvent;
import net.luis.artifactory.dto.request.NotificationRequest;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.mail.*;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingsService;
import net.luis.artifactory.util.Json;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.*;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.*;

import static net.luis.artifactory.database.Tables.*;

/**
 * Mails users about the events they chose, the same events the webhooks receive.<br>
 * <p>
 *     Events are collected for a few minutes after the first one and sent as one mail per user, because a single publish of a package
 *     stores several files. The permissions of a user are checked when the mail is created and not when the event is chosen,
 *     so a user that lost access to a repository gets no further mail about it. The collected events only live in memory.
 * </p>
 */
public class NotificationService {
	
	public static final Setting<Long> DELAY = Setting.number("notifications.mail.delay", "Mail notifications", "Collect events for",
		"Events are collected for this long after the first one and sent as one mail per user, 0 sends them within seconds", 5L, 0, 24 * 60, "minutes");
	/** The events only administrators can choose, the pages and the api behind them need an administrator as well. */
	private static final Set<String> ADMIN_EVENTS = Set.of(WebhookService.REPOSITORY_CREATED, WebhookService.REPOSITORY_DELETED, WebhookService.INTEGRITY_PROBLEM);
	
	private static final Logger LOGGER = LoggerFactory.getLogger(NotificationService.class);
	private static final Duration TICK = Duration.ofSeconds(5);
	private static final Duration TEST_COOLDOWN = Duration.ofSeconds(15);
	private static final int MAX_NAME_LENGTH = 128;
	private static final int MAX_DESCRIPTION_LENGTH = 500;
	private static final int MAX_PER_USER = 50;
	private static final int MAX_PENDING = 10_000;
	private static final int MAX_ATTEMPTS = 3;
	
	private final SqlDatabase database;
	private final MailSender mail;
	private final UserService users;
	private final AuthService auth;
	private final RepositoryService repositories;
	private final SettingsService settings;
	private final NotificationMails mails;
	private final ScheduledExecutorService executor;
	/** When the last test of a user was sent. */
	private final Map<String, Instant> tests = new ConcurrentHashMap<>();
	/** Guarded by itself. */
	private final List<Pending> pending = new ArrayList<>();
	/** The events that did not fit since the last mails, guarded by the pending events. */
	private int dropped;
	
	public NotificationService(@NonNull SqlDatabase database, @NonNull MailSender mail, @NonNull UserService users, @NonNull AuthService auth, @NonNull RepositoryService repositories,
							   @NonNull SettingsService settings, @Nullable String baseUrl) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.mail = Objects.requireNonNull(mail, "Mail sender must not be null");
		this.users = Objects.requireNonNull(users, "User service must not be null");
		this.auth = Objects.requireNonNull(auth, "Auth service must not be null");
		this.repositories = Objects.requireNonNull(repositories, "Repository service must not be null");
		this.settings = Objects.requireNonNull(settings, "Settings service must not be null");
		this.mails = new NotificationMails(baseUrl);
		this.executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("mail-notifications").daemon().factory());
		settings.register(DELAY);
	}
	
	//region Notifications of a user
	
	/**
	 * Returns the event types the user can choose: all for administrators, those about the content of repositories for users that can read at least a part of one.<br>
	 */
	@NonNull
	public List<String> availableEvents(@NonNull Principal principal) throws SqlException {
		if (principal.isAdmin()) {
			return WebhookService.EVENTS;
		}
		return this.readableRepositories(principal).isEmpty() ? List.of() : WebhookService.EVENTS.stream().filter(event -> !ADMIN_EVENTS.contains(event)).toList();
	}
	
	@NonNull
	public List<RepositoryEntity> readableRepositories(@NonNull Principal principal) throws SqlException {
		AccessResolver resolver = this.auth.resolver(principal);
		return this.repositories.list().stream().filter(repository -> resolver.access(repository).allowsAny(AccessLevel.READ)).toList();
	}
	
	@NonNull
	public List<MailNotificationEntity> list(@NonNull String username) throws SqlException {
		return this.database.from(MAIL_NOTIFICATIONS).select().where(Sql.equalTo(NOTIFICATION_USERNAME, username)).orderBy(NOTIFICATION_CREATED_AT.ascending(), NOTIFICATION_ID.ascending()).fetch();
	}
	
	/**
	 * Returns a notification of the user, null if there is none with the id or it belongs to someone else.<br>
	 */
	@Nullable
	public MailNotificationEntity get(@NonNull String username, @NonNull String id) throws SqlException {
		return this.database.from(MAIL_NOTIFICATIONS).select().where(ownedBy(username, id)).fetchOneOrNull();
	}
	
	@NonNull
	public List<NotificationEvent> eventsOf(@NonNull MailNotificationEntity notification) {
		return NotificationRule.eventsOf(notification);
	}
	
	@NonNull
	private static SqlCondition ownedBy(@NonNull String username, @NonNull String id) {
		return SqlCondition.allOf(Sql.equalTo(NOTIFICATION_ID, id), Sql.equalTo(NOTIFICATION_USERNAME, username));
	}
	
	/**
	 * Creates a notification of the user.<br>
	 *
	 * @throws HttpError 400 if a value is invalid or not available to the user, 409 if the user has too many notifications
	 */
	@NonNull
	public MailNotificationEntity create(@NonNull Principal principal, @NonNull NotificationRequest request) throws SqlException {
		MailNotificationEntity entity = this.validate(principal, request, UUID.randomUUID().toString(), Instant.now().truncatedTo(ChronoUnit.MICROS));
		if (this.list(principal.username()).size() >= MAX_PER_USER) {
			throw HttpError.conflict("A user can have at most " + MAX_PER_USER + " notifications");
		}
		this.database.from(MAIL_NOTIFICATIONS).insert(entity).execute();
		return entity;
	}
	
	/**
	 * Replaces a notification of the user.<br>
	 *
	 * @throws HttpError 400 if a value is invalid or not available to the user
	 */
	@NonNull
	public MailNotificationEntity replace(@NonNull Principal principal, @NonNull MailNotificationEntity previous, @NonNull NotificationRequest request) throws SqlException {
		MailNotificationEntity entity = this.validate(principal, request, previous.id(), previous.createdAt());
		this.database.from(MAIL_NOTIFICATIONS).update()
			.set(NOTIFICATION_NAME, entity.name())
			.set(NOTIFICATION_DESCRIPTION, entity.description())
			.set(NOTIFICATION_REPOSITORY_TYPES, entity.repositoryTypes())
			.set(NOTIFICATION_ACTIVE, entity.active())
			.set(NOTIFICATION_EVENTS, entity.events())
			.set(NOTIFICATION_REPOSITORIES, entity.repositories())
			.set(NOTIFICATION_OWN_CHANGES, entity.ownChanges())
			.where(ownedBy(principal.username(), previous.id())).execute();
		return entity;
	}
	
	public void setActive(@NonNull String username, @NonNull String id, boolean active) throws SqlException {
		this.database.from(MAIL_NOTIFICATIONS).update().set(NOTIFICATION_ACTIVE, active).where(ownedBy(username, id)).execute();
	}
	
	public int delete(@NonNull String username, @NonNull String id) throws SqlException {
		return this.database.from(MAIL_NOTIFICATIONS).delete().where(ownedBy(username, id)).execute();
	}
	
	@NonNull
	private MailNotificationEntity validate(@NonNull Principal principal, @NonNull NotificationRequest request, @NonNull String id, @NonNull Instant createdAt) throws SqlException {
		String name = request.name() == null ? "" : request.name().strip();
		if (name.isEmpty() || name.length() > MAX_NAME_LENGTH) {
			throw HttpError.badRequest("name must have between 1 and " + MAX_NAME_LENGTH + " characters");
		}
		String description = request.description() == null || request.description().isBlank() ? null : request.description().strip();
		if (description != null && description.length() > MAX_DESCRIPTION_LENGTH) {
			throw HttpError.badRequest("description must have at most " + MAX_DESCRIPTION_LENGTH + " characters");
		}
		if (request.events() == null || request.events().isEmpty()) {
			throw HttpError.badRequest("Choose at least one event");
		}
		List<String> available = this.availableEvents(principal);
		Map<String, NotificationEvent> events = new LinkedHashMap<>();
		for (NotificationEvent event : request.events()) {
			if (event == null || event.event() == null || !available.contains(event.event())) {
				throw HttpError.badRequest("Event '" + (event == null ? null : event.event()) + "' is not available, allowed: " + available);
			}
			try {
				if (events.put(event.event(), NotificationRule.validate(event)) != null) {
					throw HttpError.badRequest("Event '" + event.event() + "' is listed twice");
				}
			} catch (IllegalArgumentException e) {
				throw HttpError.badRequest(Objects.requireNonNullElse(e.getMessage(), "Invalid event"));
			}
		}
		Set<String> repositories = new LinkedHashSet<>(Objects.requireNonNullElse(request.repositories(), List.of()));
		Set<String> types = new LinkedHashSet<>(Objects.requireNonNullElse(request.repositoryTypes(), List.of()));
		boolean all = request.repositories() == null && request.repositoryTypes() == null;
		if (!all && repositories.isEmpty() && types.isEmpty()) {
			throw HttpError.badRequest("Choose at least one repository or type, or null for all of them");
		}
		for (String type : types) {
			if (RepositoryType.byId(type) == null) {
				throw HttpError.badRequest("Unknown repository type: " + type);
			}
		}
		if (!repositories.isEmpty()) {
			List<RepositoryEntity> readable = this.readableRepositories(principal);
			Set<String> ids = new LinkedHashSet<>();
			for (String repository : repositories) {
				List<String> matching = repository == null ? List.of() : readable.stream().filter(entity -> entity.isReferredBy(repository)).map(RepositoryEntity::id).toList();
				if (matching.isEmpty()) {
					throw HttpError.badRequest("No such repository: " + repository);
				}
				ids.addAll(matching);
			}
			repositories = ids;
		}
		return new MailNotificationEntity(id, principal.username(), name, request.active() == null || request.active(), Json.write(events.values()),
			all ? null : String.join(",", repositories), Boolean.TRUE.equals(request.ownChanges()), createdAt, description, types.isEmpty() ? null : String.join(",", types));
	}
	
	/**
	 * Mails the events of a notification with sample values to its user right away.<br>
	 *
	 * @throws HttpError 400 without an email address or an available event, 429 shortly after another test, 502 if the mail can not be sent, 503 if mail is not configured
	 */
	public void test(@NonNull Principal principal, @NonNull MailNotificationEntity notification) throws SqlException {
		if (!this.mail.available()) {
			throw HttpError.of(503, "Mail is not configured on this server");
		}
		String email = this.users.security(principal.username()).email();
		if (email == null) {
			throw HttpError.badRequest("Add and verify an email address first");
		}
		List<String> available = this.availableEvents(principal);
		List<String> repositories = notification.repositoryList();
		List<String> types = notification.repositoryTypeList();
		// The samples name a repository the notification is about
		RepositoryEntity repository = this.readableRepositories(principal).stream().filter(entity -> repositories.isEmpty() ? types.contains(entity.type()) : repositories.contains(entity.id()))
			.findFirst().orElse(null);
		List<NotificationMails.Entry> entries = NotificationRule.eventsOf(notification).stream().map(NotificationEvent::event).filter(available::contains)
			.map(event -> WebhookPayloads.sample(event, repository))
			.map(event -> new NotificationMails.Entry(event, NotificationRule.text(event.values(), "actor"), NotificationRule.text(event.values(), "source"))).toList();
		if (entries.isEmpty()) {
			throw HttpError.badRequest("None of the events is available to you any more");
		}
		Instant now = Instant.now();
		this.tests.values().removeIf(sent -> sent.plus(TEST_COOLDOWN).isBefore(now));
		if (this.tests.putIfAbsent(principal.username(), now) != null) {
			throw HttpError.of(429, "A test was just sent, wait a moment before sending another one");
		}
		try {
			this.mail.send(email, this.mails.test(principal.username(), notification.name(), entries));
		} catch (MailSender.MailException e) {
			LOGGER.warn("Failed to send the test of a mail notification", e);
			throw HttpError.of(502, "The mail could not be sent, try again later");
		}
	}
	//endregion
	
	//region Collecting events
	
	/**
	 * Collects an event for the next mails, called on the thread that caused the event.<br>
	 */
	public void accept(@NonNull WebhookEvent event) {
		if (!this.mail.available()) {
			return;
		}
		String actor = NotificationRule.text(event.values(), "actor");
		if (actor == null && WebhookService.ARTIFACT_DELETED.equals(event.type())) {
			// The deletion of a file does not know its user, like in the audit log it is the one of the current request
			actor = MDC.get(AuditService.USER_KEY);
		}
		synchronized (this.pending) {
			if (this.pending.size() >= MAX_PENDING) {
				this.dropped++;
				return;
			}
			this.pending.add(new Pending(event, actor, Instant.now()));
		}
	}
	
	public void start() {
		this.executor.scheduleWithFixedDelay(() -> {
			try {
				if (this.due()) {
					this.flush();
				}
			} catch (Exception e) {
				LOGGER.error("Failed to send the mail notifications, they are tried again", e);
			}
		}, TICK.toMillis(), TICK.toMillis(), TimeUnit.MILLISECONDS);
	}
	
	private boolean due() {
		Duration delay = Duration.ofMinutes(Objects.requireNonNullElse(this.settings.get(DELAY), 0L));
		synchronized (this.pending) {
			return !this.pending.isEmpty() && !this.pending.getFirst().at().plus(delay).isAfter(Instant.now());
		}
	}
	
	/**
	 * Sends the collected events, one mail per user. The events are kept if the users and repositories can not be loaded.<br>
	 */
	private void flush() throws SqlException {
		Map<String, List<NotificationRule>> rules = new LinkedHashMap<>();
		for (MailNotificationEntity entity : this.database.from(MAIL_NOTIFICATIONS).select().where(Sql.equalTo(NOTIFICATION_ACTIVE, true)).fetch()) {
			try {
				rules.computeIfAbsent(entity.username(), _ -> new ArrayList<>()).add(NotificationRule.of(entity));
			} catch (RuntimeException e) {
				// One unreadable row, e.g. of an edited backup, must not stop the mails of everyone
				LOGGER.warn("Skipped the unreadable mail notification {}", entity.id(), e);
			}
		}
		Map<String, RepositoryEntity> known = new HashMap<>();
		for (RepositoryEntity repository : this.repositories.list()) {
			known.put(repository.id(), repository);
		}
		Map<String, UserSecurityEntity> addresses = this.users.allSecurity();
		List<Pending> events;
		synchronized (this.pending) {
			events = List.copyOf(this.pending);
			this.pending.clear();
			if (this.dropped > 0) {
				LOGGER.warn("{} events are missing in the mail notifications, at most {} are collected at once", this.dropped, MAX_PENDING);
				this.dropped = 0;
			}
		}
		for (Map.Entry<String, List<NotificationRule>> subscription : rules.entrySet()) {
			String username = subscription.getKey();
			UserSecurityEntity security = addresses.get(username);
			if (security == null || security.email() == null) {
				continue;
			}
			try {
				List<NotificationMails.Entry> entries = this.entriesOf(username, subscription.getValue(), events, known);
				if (!entries.isEmpty()) {
					this.send(security.email(), this.mails.events(username, entries));
				}
			} catch (Exception e) {
				LOGGER.warn("Failed to mail the notifications of user '{}'", username, e);
			}
		}
	}
	
	/**
	 * The events at least one of the notifications of the user reacts to, an event that several of them react to is listed once.<br>
	 */
	@NonNull
	private List<NotificationMails.Entry> entriesOf(@NonNull String username, @NonNull List<NotificationRule> rules, @NonNull List<Pending> events, @NonNull Map<String, RepositoryEntity> known) throws SqlException {
		List<Pending> chosen = events.stream().filter(entry -> rules.stream().anyMatch(rule -> rule.matches(entry.event(), entry.actor(), known.get(entry.event().repositoryId())))).toList();
		UserEntity user = chosen.isEmpty() ? null : this.users.get(username);
		if (user == null) {
			return List.of();
		}
		AccessResolver resolver = this.auth.resolver(new Principal(user.username(), user.admin(), null));
		Map<String, RepositoryAccess> access = new HashMap<>();
		known.values().forEach(repository -> access.put(repository.id(), resolver.access(repository)));
		List<NotificationMails.Entry> entries = new ArrayList<>();
		for (Pending entry : chosen) {
			WebhookEvent event = entry.event();
			if (!user.admin() && (ADMIN_EVENTS.contains(event.type()) || !NotificationRule.visible(access.get(event.repositoryId()), event))) {
				continue;
			}
			String source = NotificationRule.text(event.values(), "source");
			RepositoryAccess sourceAccess = source == null ? null : access.values().stream()
				.filter(candidate -> candidate.repository().name().equals(source) && candidate.repository().type().equals(event.repositoryType())).findFirst().orElse(null);
			// The name of the repository a version came from is only told to users that can read it
			boolean tellSource = user.admin() || sourceAccess != null && sourceAccess.allowsAny(AccessLevel.READ);
			entries.add(new NotificationMails.Entry(event, entry.actor(), tellSource ? source : null));
		}
		return entries;
	}
	
	private void send(@NonNull String to, @NonNull Mail mail) throws MailSender.MailException {
		for (int attempt = 1; ; attempt++) {
			try {
				this.mail.send(to, mail);
				return;
			} catch (MailSender.MailException e) {
				if (attempt == MAX_ATTEMPTS) {
					throw e;
				}
				try {
					Thread.sleep(1000L * attempt);
				} catch (InterruptedException interrupted) {
					Thread.currentThread().interrupt();
					throw e;
				}
			}
		}
	}
	//endregion
	
	/**
	 * Sends the collected events right away, they would be lost with the memory, and stops.<br>
	 */
	public void close() {
		this.executor.execute(() -> {
			try {
				this.flush();
			} catch (Exception e) {
				LOGGER.warn("Failed to send the mail notifications before the stop", e);
			}
		});
		this.executor.shutdown();
		try {
			if (!this.executor.awaitTermination(10, TimeUnit.SECONDS)) {
				LOGGER.warn("Not all mail notifications could be sent before the stop");
				this.executor.shutdownNow();
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			this.executor.shutdownNow();
		}
	}
	
	/**
	 * @param actor The user that caused the event, null if unknown
	 */
	private record Pending(@NonNull WebhookEvent event, @Nullable String actor, @NonNull Instant at) {}
}
