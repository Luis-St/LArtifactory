package net.luis.artifactory.notification;

import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.mail.*;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingsService;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.*;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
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
	
	//region Settings of a user
	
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
	public List<String> readableRepositories(@NonNull Principal principal) throws SqlException {
		AccessResolver resolver = this.auth.resolver(principal);
		return this.repositories.list().stream().filter(repository -> resolver.access(repository).allowsAny(AccessLevel.READ)).map(RepositoryEntity::name).toList();
	}
	
	@NonNull
	public MailNotificationEntity settings(@NonNull String username) throws SqlException {
		MailNotificationEntity entity = this.database.from(MAIL_NOTIFICATIONS).select().where(Sql.equalTo(NOTIFICATION_USERNAME, username)).fetchOneOrNull();
		return entity == null ? MailNotificationEntity.empty(username) : entity;
	}
	
	/**
	 * Replaces the settings of the user.<br>
	 *
	 * @param repositories The repositories the events are limited to, null for every repository the user can read
	 * @throws HttpError 400 if an event or a repository is not available to the user, or if events are chosen for no repository
	 */
	public void update(@NonNull Principal principal, @NonNull List<String> events, @Nullable List<String> repositories, boolean ownChanges) throws SqlException {
		List<String> available = this.availableEvents(principal);
		for (String event : events) {
			if (event == null || !available.contains(event)) {
				throw HttpError.badRequest("Event '" + event + "' is not available, allowed: " + available);
			}
		}
		if (repositories != null) {
			List<String> readable = this.readableRepositories(principal);
			for (String repository : repositories) {
				if (repository == null || !readable.contains(repository)) {
					throw HttpError.badRequest("No such repository: " + repository);
				}
			}
			if (repositories.isEmpty() && !events.isEmpty()) {
				throw HttpError.badRequest("Choose at least one repository, or null for all of them");
			}
		}
		MailNotificationEntity entity = new MailNotificationEntity(principal.username(), String.join(",", new LinkedHashSet<>(events)),
			repositories == null ? null : String.join(",", new LinkedHashSet<>(repositories)), ownChanges);
		this.database.inTransaction(transaction -> {
			transaction.from(MAIL_NOTIFICATIONS).delete().where(Sql.equalTo(NOTIFICATION_USERNAME, principal.username())).execute();
			return transaction.from(MAIL_NOTIFICATIONS).insert(entity).execute();
		});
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
		String actor = text(event.values(), "actor");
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
		List<MailNotificationEntity> subscriptions = this.database.from(MAIL_NOTIFICATIONS).select().fetch().stream().filter(entity -> !entity.events().isBlank()).toList();
		Map<String, RepositoryEntity> known = new HashMap<>();
		for (RepositoryEntity repository : this.repositories.list()) {
			known.put(repository.name(), repository);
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
		for (MailNotificationEntity subscription : subscriptions) {
			UserSecurityEntity security = addresses.get(subscription.username());
			if (security == null || security.email() == null) {
				continue;
			}
			try {
				List<NotificationMails.Entry> entries = this.entriesOf(subscription, events, known);
				if (!entries.isEmpty()) {
					this.send(security.email(), this.mails.events(subscription.username(), entries));
				}
			} catch (Exception e) {
				LOGGER.warn("Failed to mail the notifications of user '{}'", subscription.username(), e);
			}
		}
	}
	
	@NonNull
	private List<NotificationMails.Entry> entriesOf(@NonNull MailNotificationEntity subscription, @NonNull List<Pending> events, @NonNull Map<String, RepositoryEntity> known) throws SqlException {
		List<Pending> chosen = events.stream().filter(entry -> chosen(subscription, entry.event(), entry.actor())).toList();
		UserEntity user = chosen.isEmpty() ? null : this.users.get(subscription.username());
		if (user == null) {
			return List.of();
		}
		AccessResolver resolver = this.auth.resolver(new Principal(user.username(), user.admin(), null));
		Map<String, RepositoryAccess> access = new HashMap<>();
		known.values().forEach(repository -> access.put(repository.name(), resolver.access(repository)));
		List<NotificationMails.Entry> entries = new ArrayList<>();
		for (Pending entry : chosen) {
			WebhookEvent event = entry.event();
			if (!user.admin() && (ADMIN_EVENTS.contains(event.type()) || !visible(access.get(event.repository()), event))) {
				continue;
			}
			String source = text(event.values(), "source");
			RepositoryAccess sourceAccess = source == null ? null : access.get(source);
			// The name of the repository a version came from is only told to users that can read it
			boolean tellSource = user.admin() || sourceAccess != null && sourceAccess.allowsAny(AccessLevel.READ);
			entries.add(new NotificationMails.Entry(event, entry.actor(), tellSource ? source : null));
		}
		return entries;
	}
	
	/**
	 * Whether the user chose the event, without its permissions.<br>
	 */
	static boolean chosen(@NonNull MailNotificationEntity subscription, @NonNull WebhookEvent event, @Nullable String actor) {
		if (!subscription.eventList().contains(event.type()) || !subscription.ownChanges() && subscription.username().equals(actor)) {
			return false;
		}
		List<String> repositories = subscription.repositoryList();
		// A new repository can not be among the chosen ones yet
		return repositories == null || WebhookService.REPOSITORY_CREATED.equals(event.type()) || repositories.contains(event.repository());
	}
	
	/**
	 * Whether the access includes reading what the event is about, a grant can be limited to some packages or paths.<br>
	 *
	 * @param access The access to the repository of the event, null if the repository does not exist any more
	 */
	static boolean visible(@Nullable RepositoryAccess access, @NonNull WebhookEvent event) {
		if (access == null) {
			return false;
		}
		String target = event.target();
		if (access.allows(AccessLevel.READ) || target == null) {
			return access.allows(AccessLevel.READ);
		}
		String packageName = event.packageName();
		if (packageName == null) {
			packageName = text(event.values(), "package");
		}
		if (packageName == null && event.details() != null) {
			packageName = text(event.details(), "package");
		}
		boolean pathBased = AccessPattern.pathBased(access.type());
		if (packageName != null) {
			if (target.startsWith(packageName + "@")) {
				return access.allowsVersion(AccessLevel.READ, packageName, target.substring(packageName.length() + 1));
			}
			if (!pathBased || target.equals(packageName)) {
				return access.allowsPackage(AccessLevel.READ, packageName);
			}
		}
		if (!pathBased) {
			return false;
		}
		return target.endsWith("/") ? access.allowsBelow(AccessLevel.READ, target) : access.allows(AccessLevel.READ, target);
	}
	
	@Nullable
	static String text(@NonNull ObjectNode node, @NonNull String name) {
		JsonNode value = node.get(name);
		return value == null || value.isNull() ? null : value.asString();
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
