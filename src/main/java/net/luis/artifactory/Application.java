package net.luis.artifactory;

import io.javalin.Javalin;
import io.javalin.compression.CompressionStrategy;
import io.javalin.config.SizeUnit;
import io.javalin.http.HandlerType;
import io.javalin.http.staticfiles.Location;
import io.javalin.json.JavalinJackson3;
import io.javalin.openapi.BasicAuth;
import io.javalin.openapi.BearerAuth;
import io.javalin.openapi.plugin.OpenApiPlugin;
import io.javalin.openapi.plugin.swagger.SwaggerPlugin;
import net.luis.artifactory.auth.*;
import net.luis.artifactory.backup.BackupService;
import net.luis.artifactory.config.*;
import net.luis.artifactory.database.DatabaseProvider;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.handler.HealthHandler;
import net.luis.artifactory.handler.admin.*;
import net.luis.artifactory.handler.format.OciHandler;
import net.luis.artifactory.handler.format.RepositoryDispatcher;
import net.luis.artifactory.http.*;
import net.luis.artifactory.integrity.IntegrityService;
import net.luis.artifactory.mail.MailSender;
import net.luis.artifactory.mail.SmtpMailSender;
import net.luis.artifactory.notification.NotificationService;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.retention.OciUntaggedCleanupJob;
import net.luis.artifactory.retention.RetentionJobs;
import net.luis.artifactory.scheduler.JobDefinition;
import net.luis.artifactory.scheduler.JobScheduler;
import net.luis.artifactory.settings.RepositorySettingsService;
import net.luis.artifactory.settings.SettingsService;
import net.luis.artifactory.signing.SignatureService;
import net.luis.artifactory.signing.TrustedKeyService;
import net.luis.artifactory.storage.*;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.vulnerability.VulnerabilityService;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.audit.SqlAuditUserProvider;
import net.luis.utils.io.database.exception.SqlException;
import org.eclipse.jetty.http.UriCompliance;
import org.jspecify.annotations.NonNull;
import org.slf4j.*;
import tools.jackson.core.JacksonException;

import java.io.InputStream;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

public class Application {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(Application.class);
	private static final List<HandlerType> REPOSITORY_METHODS = List.of(HandlerType.GET, HandlerType.HEAD, HandlerType.PUT, HandlerType.POST, HandlerType.DELETE, HandlerType.PATCH);
	/**
	 * Unreferenced blobs younger than this are kept, an upload stores its blob before the file row is committed.<br>
	 */
	private static final Duration ORPHAN_GRACE_PERIOD = Duration.ofHours(1);
	private static final Duration TEMPORARY_FILE_MAX_AGE = Duration.ofHours(24);
	/**
	 * How often the source copies of migrated blobs are deleted once they are due.<br>
	 */
	private static final Duration BLOB_DELETION_INTERVAL = Duration.ofMinutes(1);
	/**
	 * OCI blobs no manifest references are kept this long, a push uploads all blobs before its manifest.<br>
	 */
	private static final Duration OCI_BLOB_MIN_AGE = OciUntaggedCleanupJob.BLOB_MIN_AGE;
	private static final String UI_CONTENT_SECURITY_POLICY = "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; " +
		"connect-src 'self'; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'";
	/**
	 * Policy of all responses outside the web ui, package content (e.g. an uploaded .nuspec served as xml) must never run script in this origin.<br>
	 */
	private static final String CONTENT_SECURITY_POLICY = "default-src 'none'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'; sandbox";
	private static final List<String> API_DOCS_PREFIXES = List.of("/swagger", "/openapi", "/webjars/");
	public static final String MAINTENANCE_JOB = "maintenance";
	/**
	 * The version of the server, keep it in sync with the version in build.gradle.kts.<br>
	 */
	public static final String VERSION = "3.0.1";
	
	static void main() throws SqlException {
		// Before the first lookup, a connection to an upstream must use the addresses of its check and not a cached answer
		PinningResolverProvider.disableAddressCache();
		Env env = Env.ofSystem();
		MailConfig mailConfig = MailConfig.from(env);
		MailSender mail = mailConfig.enabled() ? new SmtpMailSender(mailConfig) : MailSender.disabled();
		if (!mailConfig.enabled()) {
			LOGGER.info("No smtp server configured ({}), email addresses, codes by email and password recovery are unavailable", EnvKeys.SMTP_HOST);
		}
		Server server = start(ServerConfig.from(env), DatabaseConfig.from(env), mail);
		Runtime.getRuntime().addShutdownHook(new Thread(() -> {
			LOGGER.info("Shutting down LArtifactory");
			server.stop();
			LOGGER.info("LArtifactory stopped");
		}));
	}
	
	/**
	 * Initializes the database and storage and starts the http server.<br>
	 */
	@NonNull
	public static Server start(@NonNull ServerConfig serverConfig, @NonNull DatabaseConfig databaseConfig, @NonNull MailSender mail) throws SqlException {
		DatabaseProvider databaseProvider = new DatabaseProvider(databaseConfig, SqlAuditUserProvider.empty());
		databaseProvider.initialize();
		SqlDatabase database = databaseProvider.getDatabase();
		
		// The pepper encrypts the stored credentials, the storage locations need it to read theirs
		Pepper pepper = Pepper.load(serverConfig.passwordPepper(), serverConfig.storagePath());
		CredentialCipher credentials = CredentialCipher.of(pepper);
		SettingsService settings = new SettingsService(database);
		settings.load();
		settings.register(StorageService.TEMP_CLEAR_MIN_AGE);
		settings.register(SftpStorageBackend.MAX_CHANNELS);
		StorageService storage = new StorageService(database, serverConfig.storagePath(), sftp -> new SftpStorageBackend(sftp, SftpStorageBackend.DEFAULT_TIMEOUT,
			() -> Objects.requireNonNullElse(settings.get(SftpStorageBackend.MAX_CHANNELS), (long) SftpStorageBackend.DEFAULT_MAX_CHANNELS).intValue()), credentials);
		storage.load();
		storage.checkLocalMarkers();
		BlobStore blobStore = new BlobStore(new DatabaseBlobIndex(database), storage, serverConfig.tempPath(), serverConfig.maxUploadSize(), ORPHAN_GRACE_PERIOD);
		UserService userService = new UserService(database, new PasswordHasher(pepper));
		userService.bootstrapAdmin(serverConfig.adminUsername(), serverConfig.adminPassword(), serverConfig.storagePath());
		RepositoryLookup lookup = new RepositoryLookup(database);
		WebhookService webhookService = new WebhookService(database, lookup, credentials);
		AuditService auditService = new AuditService(database, lookup);
		StorageMigrationService storageMigrations = new StorageMigrationService(database, storage, blobStore, settings, ORPHAN_GRACE_PERIOD);
		StorageSweepService storageSweeps = new StorageSweepService(database, storage, blobStore, settings);
		RepositorySettingsService repositorySettings = new RepositorySettingsService(database);
		DownloadStatisticsService downloads = new DownloadStatisticsService(database, settings);
		ArtifactService artifactService = new ArtifactService(database, blobStore, webhookService, auditService, repositorySettings, downloads);
		TokenUsageService tokenUsageService = new TokenUsageService(userService);
		DocumentService documents = new DocumentService(database);
		SignatureService signatures = new SignatureService(database, repositorySettings, new TrustedKeyService(database), blobStore);
		RepositoryService repositoryService = new RepositoryService(database, lookup, artifactService, repositorySettings, downloads, documents, signatures, credentials);
		int sealed = repositoryService.sealCredentials() + webhookService.sealCredentials();
		if (sealed > 0) {
			LOGGER.info("Encrypted {} upstream passwords and webhook secrets that were stored as plain text", sealed);
		}
		int backfilled = repositoryService.backfillKinds();
		if (backfilled > 0) {
			LOGGER.info("Stored the class of {} existing repositories", backfilled);
		}
		PermissionService permissionService = new PermissionService(database);
		AuthService authService = new AuthService(userService, permissionService, tokenUsageService, serverConfig, auditService);
		PackageService packageService = new PackageService(database);
		InetSocketAddress upstreamProxy = serverConfig.upstreamProxy() == null ? null : ServerConfig.upstreamProxyAddress(serverConfig.upstreamProxy());
		if (upstreamProxy != null) {
			LOGGER.warn("Remote repositories connect through the proxy {}, it resolves the hosts itself, so it has to refuse internal addresses, the server can not pin the addresses it checked",
				serverConfig.upstreamProxy());
		}
		ProxyService proxyService = new ProxyService(serverConfig.maxUploadSize(), upstreamProxy, lookup::reference);
		JobScheduler scheduler = new JobScheduler(database, settings, repositorySettings, repositoryService);
		IntegrityService integrity = new IntegrityService(database, artifactService, packageService, repositoryService, proxyService, auditService, webhookService, settings, repositorySettings);
		VulnerabilityService vulnerabilities = new VulnerabilityService(database, settings, repositorySettings, packageService, artifactService, repositoryService, webhookService, scheduler);
		SigningKeys signingKeys = new SigningKeys(serverConfig);
		NotificationService notifications = new NotificationService(database, mail, userService, authService, repositoryService, settings, serverConfig.baseUrl());
		webhookService.onEvent(notifications::accept);
		BackupService backups = new BackupService(serverConfig, database, artifactService, repositoryService, pepper, signingKeys, settings, authService, auditService, storage, webhookService);
		Services services = new Services(
			serverConfig,
			userService,
			new GroupService(database),
			permissionService,
			authService,
			new AccountSecurityService(userService, authService, pepper, mail, serverConfig, auditService, tokenUsageService),
			tokenUsageService,
			repositoryService,
			artifactService,
			packageService,
			new BodyReader(Math.min(serverConfig.maxBufferedUploadSize(), serverConfig.maxUploadSize() * 2), Runtime.getRuntime().maxMemory()),
			auditService,
			webhookService,
			notifications,
			proxyService,
			settings,
			repositorySettings,
			scheduler,
			downloads,
			documents,
			storage,
			storageMigrations,
			storageSweeps,
			signingKeys,
			signatures,
			integrity,
			vulnerabilities,
			backups,
			database
		);
		services.scheduler().register(maintenanceJob(services));
		services.scheduler().register(storageSweepJob(services));
		RetentionJobs.register(services);
		RepositoryDispatcher dispatcher = new RepositoryDispatcher(services);
		services.scheduler().register(SignatureHandler.signatureJob(services, dispatcher));
		services.scheduler().register(integrity.job());
		services.scheduler().register(vulnerabilities.job());
		services.scheduler().register(backups.job());
		services.scheduler().every("download-statistics", DownloadStatisticsService.FLUSH_INTERVAL, downloads::flush);
		services.scheduler().every("blob-deletions", BLOB_DELETION_INTERVAL, blobStore::processDeletions);
		
		Javalin app = createApp(services, databaseProvider, dispatcher).start(serverConfig.port());
		LOGGER.info("LArtifactory started on port {}", app.port());
		services.scheduler().start();
		notifications.start();
		// The test results of the locations are kept in memory, a remote location gets its marker checked by its test, an unreachable server only delays its own result
		Thread.ofVirtual().name("storage-test").start(storage::testAll);
		storageMigrations.resumeInterrupted();
		return new Server(app, databaseProvider, services);
	}
	
	/**
	 * Removes orphaned blobs in every storage location, the due source copies of migrated blobs, stale temporary files, expired sessions, expired audit entries, the download statistics of deleted files,
	 * the documents of deleted versions, the signatures and signature results of deleted files, the integrity results of deleted files and the vulnerability results of deleted versions.<br>
	 * Its interval defaults to {@code ARTIFACTORY_MAINTENANCE_INTERVAL_MINUTES}, administrators can change it and disable the job in the settings.<br>
	 */
	@NonNull
	static JobDefinition maintenanceJob(@NonNull Services services) {
		return JobDefinition.builder(MAINTENANCE_JOB, "Maintenance", _ -> {
			BlobStore.SweepResult sweep = services.artifacts().sweepOrphanedBlobs();
			int copies = services.artifacts().blobStore().processDeletions();
			int temporary = services.artifacts().blobStore().cleanTemporaryFiles(TEMPORARY_FILE_MAX_AGE);
			int sessions = services.users().deleteExpiredSessions();
			int ociBlobs = OciHandler.collectGarbage(services, OCI_BLOB_MIN_AGE);
			int audit = services.audit().prune(services.config().auditRetentionDays());
			int statistics = services.downloads().prune();
			int documents = services.documents().prune();
			int signatures = services.signatures().prune();
			int integrity = services.integrity().prune();
			int vulnerabilities = services.vulnerabilities().prune();
			services.auth().cleanup();
			services.security().cleanup();
			StringBuilder summary = new StringBuilder("Removed " + sweep.deleted() + " orphaned blobs, " + copies + " copies of migrated blobs, " + temporary + " temporary files, " + sessions
				+ " expired sessions, " + ociBlobs + " unreferenced OCI blobs, "
				+ audit + " expired audit entries, the statistics of " + statistics + " deleted files, the documents of " + documents + " deleted versions, " + signatures
				+ " signatures and signature results of deleted files, " + integrity + " integrity results of deleted files and blobs and " + vulnerabilities + " vulnerability results of deleted versions");
			// An unreachable storage location never fails the job, the other locations are swept and the summary names the skipped ones
			if (!sweep.unreachable().isEmpty()) {
				summary.append(". Skipped the unreachable storage locations ").append(String.join(", ", sweep.unreachable()));
			}
			return summary.toString();
		}).description("Cleans up what nothing refers to any more, such as orphaned blobs, old temporary files, expired sessions and audit entries older than the audit retention. "
			+ "Keep it enabled, otherwise deleted content keeps using storage")
			.interval(Duration.ofMinutes(services.config().maintenanceIntervalMinutes()))
			.build();
	}
	
	/**
	 * Lists the storage locations one prefix directory at a time to delete stray copies, content without a record and leftover temporary files and to report missing blobs.<br>
	 * A run continues the passes in progress for a limited time, a new pass of a location starts once {@link StorageSweepService#FULL_INTERVAL} passed or an administrator requested one.<br>
	 */
	@NonNull
	static JobDefinition storageSweepJob(@NonNull Services services) {
		return JobDefinition.builder(StorageSweepService.JOB, "Full storage sweep", context -> services.storageSweeps().run(services.artifacts()::isReferenced, context::cancelled))
			.description("Walks through every storage location, deletes files the database does not know and reports blobs that are missing. "
				+ "A run works for at most " + StorageSweepService.RUN_BUDGET.toMinutes() + " minutes and the next run continues where it stopped, a location is swept again after the full sweep interval of the storage settings")
			.interval(Duration.ofHours(1))
			.build();
	}
	
	@NonNull
	private static Javalin createApp(@NonNull Services services, @NonNull DatabaseProvider databaseProvider, @NonNull RepositoryDispatcher dispatcher) {
		ServerConfig serverConfig = services.config();
		var healthHandler = new HealthHandler(databaseProvider, serverConfig.apiDocsEnabled());
		var browseHandler = new BrowseHandler(services);
		AtomicBoolean proxyWarned = new AtomicBoolean();
		var repositoryAdminHandler = new RepositoryAdminHandler(services);
		var userAdminHandler = new UserAdminHandler(services);
		var groupAdminHandler = new GroupAdminHandler(services);
		var accountHandler = new AccountHandler(services);
		var notificationHandler = new NotificationHandler(services);
		var auditAdminHandler = new AuditAdminHandler(services);
		var webhookAdminHandler = new WebhookAdminHandler(services);
		var settingsAdminHandler = new SettingsAdminHandler(services);
		var promotionHandler = new PromotionHandler(services, dispatcher);
		var uploadHandler = new UploadHandler(services, dispatcher);
		var storageAdminHandler = new StorageAdminHandler(services);
		var signatureHandler = new SignatureHandler(services, dispatcher);
		var integrityHandler = new IntegrityHandler(services);
		var vulnerabilityHandler = new VulnerabilityHandler(services);
		var backupHandler = new BackupHandler(services);
		
		return Javalin.create(config -> {
			config.startup.showJavalinBanner = false;
			config.http.defaultContentType = "application/json";
			config.http.compressionStrategy = CompressionStrategy.NONE;
			// Only applies to bodies read as a whole (json requests), uploads are streamed or read through the BodyReader with their own limits
			config.http.maxRequestSize = BodyReader.MAX_JSON_BODY;
			config.jsonMapper(new JavalinJackson3(Json.MAPPER, false));
			
			// Package managers send encoded slashes (npm: @scope%2fname), which jetty rejects by default
			config.jetty.modifyHttpConfiguration(httpConfig -> httpConfig.setUriCompliance(UriCompliance.LEGACY));
			config.jetty.modifyServletContextHandler(handler -> handler.getServletHandler().setDecodeAmbiguousURIs(true));
			config.jetty.multipartConfig.maxFileSize(serverConfig.maxUploadSize(), SizeUnit.BYTES);
			config.jetty.multipartConfig.maxTotalRequestSize(serverConfig.maxUploadSize() * 2, SizeUnit.BYTES);
			config.jetty.multipartConfig.maxInMemoryFileSize(1, SizeUnit.MB);
			config.jetty.multipartConfig.cacheDirectory(serverConfig.tempPath().toString());
			
			// The OpenAPI spec and Swagger UI are served without authentication, keep them disabled unless explicitly enabled.
			if (serverConfig.apiDocsEnabled()) {
				config.registerPlugin(new OpenApiPlugin(pluginConfig ->
					pluginConfig.withDefinitionConfiguration((_, definition) ->
						definition.info(info ->
								info.title("LArtifactory").version(VERSION).description("Artifact repository management API")
							)
							// Administration and token management require a password (basic) or a session from POST /api/session (bearer),
							// the read endpoints also accept access tokens as bearer token or as basic password with the user __token__
							.withSecurityScheme("basicAuth", new BasicAuth())
							.withSecurityScheme("bearerAuth", new BearerAuth())
							.withGlobalSecurity("basicAuth", _ -> {})
							.withGlobalSecurity("bearerAuth", _ -> {})
					)
				));
				config.registerPlugin(new SwaggerPlugin());
			}
			
			// Web ui (built from ui/ into the classpath), client side routing uses the url hash
			config.staticFiles.add(staticFiles -> {
				staticFiles.hostedPath = "/ui";
				staticFiles.directory = "/ui";
				staticFiles.location = Location.CLASSPATH;
				staticFiles.headers.put("Content-Security-Policy", UI_CONTENT_SECURITY_POLICY);
				staticFiles.headers.put("X-Frame-Options", "DENY");
				staticFiles.headers.put("Referrer-Policy", "no-referrer");
				staticFiles.headers.put("X-Content-Type-Options", "nosniff");
			});
			config.spaRoot.addFile("/ui", "/ui/index.html", Location.CLASSPATH);
			
			config.routes.before(ctx -> {
				String traceId = UUID.randomUUID().toString();
				MDC.put("trace_id", traceId);
				MDC.put(AuditService.IP_KEY, Requests.clientIp(ctx, serverConfig));
				// Behind a reverse proxy every client has the address of the proxy unless it is trusted, which makes the login
				// lockout, token ip allowlists and the audit log addresses apply to the proxy instead of the clients
				if (!serverConfig.trustProxy() && ctx.header("X-Forwarded-For") != null && proxyWarned.compareAndSet(false, true)) {
					LOGGER.warn("Requests carry X-Forwarded-For but {} is not set, all clients behind the proxy share its address {} for the login lockout, token ip allowlists and the audit log",
						EnvKeys.TRUST_PROXY, ctx.req().getRemoteAddr());
				}
				ctx.attribute("trace_id", traceId);
				ctx.attribute("request_start", System.nanoTime());
				// Prevent browsers from MIME sniffing uploaded artifacts (e.g. a stored .html/.svg) into active content
				ctx.header("X-Content-Type-Options", "nosniff");
				ctx.header("Referrer-Policy", "no-referrer");
				if ("/ui".equals(ctx.path()) || ctx.path().startsWith("/ui/")) {
					ctx.header("Content-Security-Policy", UI_CONTENT_SECURITY_POLICY);
					ctx.header("X-Frame-Options", "DENY");
				} else if (!serverConfig.apiDocsEnabled() || API_DOCS_PREFIXES.stream().noneMatch(ctx.path()::startsWith)) {
					ctx.header("Content-Security-Policy", CONTENT_SECURITY_POLICY);
				}
			});
			
			config.routes.before(dispatcher::handleMappedHost);
			
			config.routes.after(ctx -> {
				Long start = ctx.attribute("request_start");
				if (start != null) {
					MDC.put("duration_ms", String.valueOf((System.nanoTime() - start) / 1_000_000));
				}
				
				LOGGER.info("{} {} {}", ctx.method(), Requests.sanitizePath(ctx.path()), ctx.status());
				MDC.clear();
			});
			
			config.routes.exception(HttpError.class, (e, ctx) -> {
				ctx.status(e.status());
				// The web ui handles authentication itself, a challenge would open the login dialog of the browser
				boolean ui = "XMLHttpRequest".equals(ctx.header("X-Requested-With"));
				e.headers().forEach((name, value) -> {
					if (!ui || !"WWW-Authenticate".equalsIgnoreCase(name)) {
						ctx.header(name, value);
					}
				});
				if (e.body() != null && !"HEAD".equalsIgnoreCase(ctx.req().getMethod())) {
					// The management api answers the documented ErrorResponse json, the package protocols keep their plain text errors
					boolean api = ctx.path().startsWith("/api/");
					if (api && "text/plain".equals(e.contentType())) {
						ctx.json(new ErrorResponse(e.body()));
					} else {
						ctx.contentType(e.contentType() == null ? "text/plain" : e.contentType()).result(e.body());
					}
				} else {
					ctx.result("");
				}
			});
			config.routes.exception(AbortedResponse.class, (e, ctx) -> {
				// The response was aborted after its body started, an error body would be appended to it, so nothing is written
				LOGGER.warn("Aborted the response of {} {}: {}", ctx.method(), Requests.sanitizePath(ctx.path()), e.getMessage());
			});
			config.routes.exception(JacksonException.class, (e, ctx) -> {
				ctx.status(400).json(new ErrorResponse("Invalid json", e.getOriginalMessage()));
			});
			config.routes.exception(Exception.class, (e, ctx) -> {
				// A concurrent request created the same row (e.g. the same package version) first
				if (SqlErrors.isUniqueViolation(e)) {
					ctx.status(409).json(new ErrorResponse("Conflict", "The resource was created concurrently, retry the request"));
					return;
				}
				// A request supplied value (path, package name, version) exceeds the length of its column
				if (SqlErrors.isValueTooLong(e)) {
					ctx.status(400).json(new ErrorResponse("Bad request", "A value of the request is too long"));
					return;
				}
				LOGGER.error("Unhandled exception on {} {}", ctx.method(), Requests.sanitizePath(ctx.path()), e);
				ctx.status(500).json(new ErrorResponse("Internal server error"));
			});
			
			// Health
			config.routes.get("/health", healthHandler::health);
			config.routes.get("/health/live", healthHandler::live);
			config.routes.get("/health/ready", healthHandler::ready);
			
			// Web ui
			config.routes.get("/", ctx -> ctx.redirect("/ui/"));
			// Trailing slashes are ignored when matching, so this route also receives /ui/ and must only redirect the bare path
			config.routes.get("/ui", ctx -> {
				if (!ctx.req().getRequestURI().endsWith("/")) {
					ctx.redirect("/ui/");
					return;
				}
				InputStream index = Application.class.getResourceAsStream("/ui/index.html");
				if (index == null) {
					throw HttpError.notFound("The web ui is not packaged, build it with ./gradlew buildUi");
				}
				ctx.contentType("text/html; charset=utf-8").result(index);
			});
			
			// Management api
			config.routes.get("/api/me", userAdminHandler::me);
			config.routes.post("/api/session", userAdminHandler::createSession);
			config.routes.delete("/api/session", userAdminHandler::deleteSession);
			config.routes.post("/api/session/mfa", userAdminHandler::completeMfa);
			config.routes.post("/api/session/mfa/email", userAdminHandler::sendMfaEmail);
			config.routes.get("/api/account/security", accountHandler::get);
			config.routes.post("/api/account/email", accountHandler::requestEmail);
			config.routes.post("/api/account/email/verify", accountHandler::verifyEmail);
			config.routes.post("/api/account/email/remove", accountHandler::removeEmail);
			config.routes.post("/api/account/mfa/totp/setup", accountHandler::setupTotp);
			config.routes.post("/api/account/mfa/totp/enable", accountHandler::enableTotp);
			config.routes.post("/api/account/mfa/email/enable", accountHandler::enableEmail);
			config.routes.post("/api/account/mfa/email/code", accountHandler::sendConfirmationCode);
			config.routes.post("/api/account/mfa/recovery-codes", accountHandler::regenerateRecoveryCodes);
			config.routes.post("/api/account/mfa/{method}/disable", accountHandler::disable);
			config.routes.get("/api/password-reset", accountHandler::resetAvailable);
			config.routes.post("/api/password-reset", accountHandler::requestReset);
			config.routes.post("/api/password-reset/check", accountHandler::checkReset);
			config.routes.post("/api/password-reset/complete", accountHandler::completeReset);
			config.routes.get("/api/repositories", repositoryAdminHandler::list);
			config.routes.post("/api/repositories", repositoryAdminHandler::create);
			config.routes.get("/api/repositories/{type}/{name}", repositoryAdminHandler::get);
			config.routes.patch("/api/repositories/{type}/{name}", repositoryAdminHandler::update);
			config.routes.delete("/api/repositories/{type}/{name}", repositoryAdminHandler::delete);
			config.routes.get("/api/repositories/{type}/{name}/packages", repositoryAdminHandler::packages);
			config.routes.delete("/api/repositories/{type}/{name}/packages", repositoryAdminHandler::deletePackage);
			config.routes.get("/api/repositories/{type}/{name}/files", repositoryAdminHandler::files);
			config.routes.get("/api/repositories/{type}/{name}/settings", repositoryAdminHandler::settings);
			config.routes.patch("/api/repositories/{type}/{name}/settings", repositoryAdminHandler::updateSettings);
			config.routes.get("/api/repositories/{type}/{name}/packages/<package>", browseHandler::pkg);
			config.routes.get("/api/repositories/{type}/{name}/tree", browseHandler::tree);
			config.routes.get("/api/repositories/{type}/{name}/documents", browseHandler::documents);
			config.routes.post("/api/repositories/{type}/{name}/promote", promotionHandler::promote);
			config.routes.post("/api/repositories/{type}/{name}/upload", uploadHandler::upload);
			config.routes.get("/api/repositories/{type}/{name}/trusted-keys", signatureHandler::list);
			config.routes.post("/api/repositories/{type}/{name}/trusted-keys", signatureHandler::add);
			config.routes.delete("/api/repositories/{type}/{name}/trusted-keys/{fingerprint}", signatureHandler::remove);
			config.routes.get("/api/repositories/{type}/{name}/signatures", signatureHandler::signatures);
			config.routes.get("/api/repositories/{type}/{name}/signing-key", signatureHandler::signingKey);
			config.routes.get("/api/repositories/{type}/{name}/integrity", integrityHandler::repository);
			config.routes.post("/api/repositories/{type}/{name}/integrity/repair", integrityHandler::repair);
			config.routes.get("/api/repositories/{type}/{name}/vulnerabilities", vulnerabilityHandler::version);
			config.routes.post("/api/repositories/{type}/{name}/vulnerabilities/scan", vulnerabilityHandler::scan);
			config.routes.get("/api/integrity", integrityHandler::list);
			config.routes.get("/api/integrity/coverage", integrityHandler::coverage);
			config.routes.post("/api/integrity/repair", integrityHandler::repairAll);
			config.routes.get("/api/vulnerabilities", vulnerabilityHandler::list);
			config.routes.get("/api/summary", browseHandler::summary);
			config.routes.get("/api/packages", browseHandler::packages);
			config.routes.get("/api/files", browseHandler::files);
			config.routes.get("/api/search", browseHandler::search);
			config.routes.post("/api/downloads", browseHandler::download);
			config.routes.get("/api/users", userAdminHandler::listUsers);
			config.routes.post("/api/users", userAdminHandler::createUser);
			config.routes.patch("/api/users/{username}", userAdminHandler::updateUser);
			config.routes.delete("/api/users/{username}", userAdminHandler::deleteUser);
			config.routes.delete("/api/users/{username}/mfa", userAdminHandler::resetMfa);
			config.routes.get("/api/users/{username}/access", userAdminHandler::userAccess);
			config.routes.get("/api/groups", groupAdminHandler::list);
			config.routes.post("/api/groups", groupAdminHandler::create);
			config.routes.get("/api/groups/{name}", groupAdminHandler::get);
			config.routes.patch("/api/groups/{name}", groupAdminHandler::update);
			config.routes.delete("/api/groups/{name}", groupAdminHandler::delete);
			config.routes.put("/api/groups/{name}/members/{username}", groupAdminHandler::addMember);
			config.routes.delete("/api/groups/{name}/members/{username}", groupAdminHandler::removeMember);
			config.routes.get("/api/permissions", userAdminHandler::listPermissions);
			config.routes.put("/api/permissions", userAdminHandler::setPermission);
			config.routes.delete("/api/permissions", userAdminHandler::deletePermission);
			config.routes.get("/api/tokens", userAdminHandler::listTokens);
			config.routes.post("/api/tokens", userAdminHandler::createToken);
			config.routes.delete("/api/tokens/{id}", userAdminHandler::deleteToken);
			config.routes.get("/api/audit", auditAdminHandler::list);
			config.routes.get("/api/notifications", notificationHandler::list);
			config.routes.post("/api/notifications", notificationHandler::create);
			config.routes.get("/api/notifications/options", notificationHandler::options);
			config.routes.get("/api/notifications/{id}", notificationHandler::get);
			config.routes.put("/api/notifications/{id}", notificationHandler::replace);
			config.routes.patch("/api/notifications/{id}", notificationHandler::setActive);
			config.routes.delete("/api/notifications/{id}", notificationHandler::delete);
			config.routes.post("/api/notifications/{id}/test", notificationHandler::test);
			config.routes.get("/api/webhooks", webhookAdminHandler::list);
			config.routes.post("/api/webhooks", webhookAdminHandler::create);
			config.routes.get("/api/webhooks/events", webhookAdminHandler::events);
			config.routes.get("/api/webhooks/{id}", webhookAdminHandler::get);
			config.routes.patch("/api/webhooks/{id}", webhookAdminHandler::update);
			config.routes.delete("/api/webhooks/{id}", webhookAdminHandler::delete);
			config.routes.post("/api/webhooks/{id}/test", webhookAdminHandler::test);
			config.routes.get("/api/webhooks/{id}/deliveries", webhookAdminHandler::deliveries);
			config.routes.get("/api/settings", settingsAdminHandler::list);
			config.routes.patch("/api/settings", settingsAdminHandler::update);
			config.routes.get("/api/jobs", settingsAdminHandler::jobs);
			config.routes.post("/api/jobs/{name}/run", settingsAdminHandler::run);
			config.routes.get("/api/storage/locations", storageAdminHandler::list);
			config.routes.post("/api/storage/locations", storageAdminHandler::create);
			config.routes.post("/api/storage/locations/host-key", storageAdminHandler::hostKey);
			config.routes.get("/api/storage/locations/{id}", storageAdminHandler::get);
			config.routes.patch("/api/storage/locations/{id}", storageAdminHandler::update);
			config.routes.delete("/api/storage/locations/{id}", storageAdminHandler::delete);
			config.routes.post("/api/storage/locations/{id}/test", storageAdminHandler::test);
			config.routes.post("/api/storage/locations/{id}/write-target", storageAdminHandler::writeTarget);
			config.routes.post("/api/storage/locations/{id}/sweep", storageAdminHandler::sweep);
			config.routes.get("/api/storage/migrations", storageAdminHandler::migrations);
			config.routes.post("/api/storage/migrations", storageAdminHandler::startMigration);
			config.routes.get("/api/storage/migrations/{id}", storageAdminHandler::migration);
			config.routes.post("/api/storage/migrations/{id}/pause", storageAdminHandler::pauseMigration);
			config.routes.post("/api/storage/migrations/{id}/resume", storageAdminHandler::resumeMigration);
			config.routes.post("/api/storage/migrations/{id}/cancel", storageAdminHandler::cancelMigration);
			config.routes.get("/api/storage/temp", storageAdminHandler::temporaryFiles);
			config.routes.post("/api/storage/temp/clear", storageAdminHandler::clearTemporaryFiles);
			config.routes.get("/api/backups", backupHandler::list);
			config.routes.post("/api/backups", backupHandler::create);
			config.routes.post("/api/backups/upload", backupHandler::upload);
			config.routes.post("/api/backups/estimate", backupHandler::estimate);
			config.routes.get("/api/backups/{id}", backupHandler::get);
			config.routes.delete("/api/backups/{id}", backupHandler::delete);
			config.routes.get("/api/backups/{id}/download", backupHandler::download);
			config.routes.post("/api/backups/{id}/inspect", backupHandler::inspect);
			config.routes.post("/api/backups/{id}/import", backupHandler::startImport);
			config.routes.post("/api/backups/{id}/verify", backupHandler::verify);
			
			// OCI distribution api, Docker only supports it at the root of the host
			for (HandlerType method : REPOSITORY_METHODS) {
				config.routes.addHttpHandler(method, "/v2", dispatcher::handleRegistry);
				config.routes.addHttpHandler(method, "/v2/<path>", dispatcher::handleRegistry);
			}
			
			// Repositories: /{type}/{repository}/...
			for (RepositoryType type : RepositoryType.values()) {
				for (HandlerType method : REPOSITORY_METHODS) {
					config.routes.addHttpHandler(method, "/" + type.id() + "/{repository}", dispatcher::handle);
					config.routes.addHttpHandler(method, "/" + type.id() + "/{repository}/<path>", dispatcher::handle);
				}
			}
		});
	}
	
	/**
	 * A running server with its resources.<br>
	 */
	public record Server(@NonNull Javalin app, @NonNull DatabaseProvider databaseProvider, @NonNull Services services) {
		
		public int port() {
			return this.app.port();
		}
		
		public void stop() {
			this.services.scheduler().close();
			this.services.storageMigrations().close();
			this.services.backups().close();
			this.services.vulnerabilities().close();
			this.app.stop();
			// Downloads counted since the last flush would otherwise be lost
			this.services.downloads().flush();
			this.services.webhooks().close();
			// The collected events only live in memory
			this.services.notifications().close();
			this.services.storage().close();
			try {
				this.databaseProvider.close();
			} catch (SqlException e) {
				LOGGER.error("Failed to close database provider", e);
			}
		}
	}
}
