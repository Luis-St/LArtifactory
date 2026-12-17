package net.luis.artifactory.backup;

import net.luis.artifactory.auth.AuthService;
import net.luis.artifactory.auth.Pepper;
import net.luis.artifactory.config.EnvKeys;
import net.luis.artifactory.config.ServerConfig;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.scheduler.JobContext;
import net.luis.artifactory.scheduler.JobDefinition;
import net.luis.artifactory.scheduler.JobScheduler;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingsService;
import net.luis.artifactory.storage.StorageService;
import net.luis.artifactory.util.Json;
import net.luis.utils.io.database.SqlDatabase;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.file.*;
import java.security.SecureRandom;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The archives of the backup directory: exports, scheduled backups, uploads and their imports, administrators only.<br>
 * <p>
 *     Exports and imports run one after the other on a background thread and write their archive into the backup directory instead of into the response,
 *     because an archive of a large instance takes longer than a request may stay open, can be downloaded several times and survives a broken connection.
 *     One operation at a time keeps the load of a backup on the database and the disk bounded, and an import never reads an archive that is still written.
 *     Every archive has a file {@code <id>.json} next to it with its state, so the list survives a restart, an operation interrupted by a restart is marked as failed.
 * </p>
 */
public class BackupService implements AutoCloseable {

	private static final Logger LOGGER = LoggerFactory.getLogger(BackupService.class);
	public static final String JOB = "backup";
	public static final String GROUP = "Backup";
	public static final Setting<Long> KEEP = Setting.number("backup.keep", GROUP, "Kept scheduled backups",
		"Number of scheduled backups that are kept, the oldest are deleted after a new one was written", 7L, 1, 1000, "backups");
	public static final Setting<String> REPOSITORIES = Setting.text("backup.repositories", GROUP, "Repositories",
		"Comma separated repositories a scheduled backup holds, empty for a full backup of the instance", null, 4000);
	public static final Setting<Boolean> AUDIT = Setting.flag("backup.include-audit", GROUP, "Include the audit log", "Scheduled full backups carry the audit log", true);
	public static final Setting<Boolean> STATISTICS = Setting.flag("backup.include-statistics", GROUP, "Include download statistics", "Scheduled backups carry the download statistics", true);
	public static final Setting<Boolean> CACHE = Setting.flag("backup.include-cache", GROUP, "Include cached content",
		"Scheduled backups carry the cached files and metadata of remote repositories, they can be fetched from the upstream again", false);
	private static final Pattern ID_PATTERN = Pattern.compile("[0-9]{8}-[0-9]{6}-[0-9a-f]{6}");
	private static final DateTimeFormatter ID_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);
	private static final SecureRandom RANDOM = new SecureRandom();
	/**
	 * Space an upload leaves free on the disk of the backup directory.<br>
	 */
	private static final long UPLOAD_RESERVE = 256L * 1024 * 1024;
	private final ServerConfig config;
	private final Path directory;
	private final AuditService audit;
	private final BackupExporter exporter;
	private final BackupImporter importer;
	private final ExecutorService executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name("backup").daemon().factory());
	private final Map<String, BackupArchive> archives = new ConcurrentHashMap<>();
	private final Map<String, Progress> progress = new ConcurrentHashMap<>();
	private volatile boolean closed;

	public BackupService(@NonNull ServerConfig config, @NonNull SqlDatabase database, @NonNull ArtifactService artifacts, @NonNull RepositoryService repositories, @NonNull Pepper pepper,
						 @NonNull SigningKeys signingKeys, @NonNull SettingsService settings, @NonNull AuthService auth, @NonNull AuditService audit, @NonNull StorageService storage,
						 @NonNull WebhookService webhooks) {
		this.config = Objects.requireNonNull(config, "Config must not be null");
		this.directory = config.backupPath();
		this.audit = Objects.requireNonNull(audit, "Audit service must not be null");
		this.exporter = new BackupExporter(database, artifacts.blobStore(), pepper, signingKeys);
		this.importer = new BackupImporter(config, database, artifacts, repositories, pepper, signingKeys, settings, auth, storage, webhooks);
		settings.register(KEEP);
		settings.register(REPOSITORIES);
		settings.register(AUDIT);
		settings.register(STATISTICS);
		settings.register(CACHE);
		try {
			// The archives carry the content and the secrets of the instance, a new backup directory is only readable by the server
			BackupExporter.createPrivateDirectory(this.directory);
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to create the backup directory " + this.directory, e);
		}
		this.load();
	}

	@NonNull
	private static String newId() {
		return ID_FORMAT.format(Instant.now()) + "-" + HexFormat.of().formatHex(RANDOM.generateSeed(0).length == 0 ? randomBytes() : randomBytes());
	}

	private static byte @NonNull [] randomBytes() {
		byte[] bytes = new byte[3];
		RANDOM.nextBytes(bytes);
		return bytes;
	}

	@NonNull
	private static String message(@NonNull Throwable e) {
		return Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName());
	}

	/**
	 * Splits the comma separated repositories of {@link #REPOSITORIES}.<br>
	 */
	@NonNull
	static List<String> parseRepositories(@Nullable String value) {
		if (value == null) {
			return List.of();
		}
		return Arrays.stream(value.split(",")).map(String::strip).filter(name -> !name.isEmpty()).distinct().toList();
	}

	@NonNull
	public Path directory() {
		return this.directory;
	}

	/**
	 * The passphrase of a request, either typed or the passphrase of the scheduled backups, which is never sent to the client,
	 * so an administrator can encrypt or open an archive with it without knowing it.<br>
	 *
	 * @param given The passphrase of the request, null or empty for none
	 * @param useServer Whether the passphrase of the scheduled backups is used
	 * @return The passphrase, null if the request has none
	 * @throws HttpError 400 if both are given or the server has no passphrase
	 */
	@Nullable
	public String passphrase(@Nullable String given, boolean useServer) {
		return resolvePassphrase(given, useServer, this.config.backupPassphrase());
	}

	@Nullable
	static String resolvePassphrase(@Nullable String given, boolean useServer, @Nullable String server) {
		boolean typed = given != null && !given.isEmpty();
		if (!useServer) {
			return typed ? given : null;
		}
		if (typed) {
			throw HttpError.badRequest("Either enter a passphrase or use the passphrase of the server, not both");
		}
		if (server == null) {
			throw HttpError.badRequest(EnvKeys.BACKUP_PASSPHRASE + " is not set, the server has no passphrase");
		}
		return server;
	}

	//region Archives
	private void load() {
		try (Stream<Path> files = Files.list(this.directory)) {
			for (Path file : files.toList()) {
				String name = file.getFileName().toString();
				if (!name.endsWith(".json") || !ID_PATTERN.matcher(name.substring(0, name.length() - 5)).matches()) {
					continue;
				}
				try {
					BackupArchive archive = Json.MAPPER.readValue(Files.readAllBytes(file), BackupArchive.class);
					if (archive.busy()) {
						archive = this.interrupted(archive);
					}
					this.archives.put(archive.id(), archive);
				} catch (Exception e) {
					LOGGER.warn("Failed to read the backup {}", file, e);
				}
			}
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to list the backup directory " + this.directory, e);
		}
	}

	/**
	 * Marks the operation of an archive that a restart interrupted as failed, a partial archive is deleted.<br>
	 */
	@NonNull
	private BackupArchive interrupted(@NonNull BackupArchive archive) throws IOException {
		String error = "Interrupted by a restart of the server";
		BackupArchive result = archive;
		if (BackupArchive.QUEUED.equals(archive.status()) || BackupArchive.RUNNING.equals(archive.status())) {
			Files.deleteIfExists(this.partFile(archive.id()));
			BackupExporter.deleteDirectory(this.workDirectory(archive.id()));
			result = result.withStatus(BackupArchive.FAILED, Instant.now(), 0, null, error, archive.warnings());
		}
		ImportReport report = result.lastImport();
		if (report != null && (BackupArchive.QUEUED.equals(report.status()) || BackupArchive.RUNNING.equals(report.status()))) {
			result = result.withImport(new ImportReport(BackupArchive.FAILED, report.mode(), report.conflict(), report.startedAt(), report.startedBy(), Instant.now(), List.of(), Map.of(), 0, 0,
				report.warnings(), error + ", the import was rolled back"));
		}
		Verification verification = result.lastVerify();
		if (verification != null && verification.busy()) {
			result = result.withVerification(new Verification(BackupArchive.FAILED, verification.startedAt(), verification.startedBy(), Instant.now(), 0, 0, error));
		}
		this.save(result);
		return result;
	}

	@NonNull
	private Path archiveFile(@NonNull String id) {
		return this.directory.resolve(id + ".archive");
	}

	@NonNull
	private Path partFile(@NonNull String id) {
		return this.directory.resolve(id + ".archive.part");
	}

	@NonNull
	private Path workDirectory(@NonNull String id) {
		return this.directory.resolve(id + ".tables");
	}

	/**
	 * Changes the state of an archive based on its current state, so concurrent changes of an export, an import and an inspection never overwrite each other.<br>
	 */
	@NonNull
	private synchronized BackupArchive update(@NonNull String id, @NonNull UnaryOperator<BackupArchive> change) {
		BackupArchive archive = change.apply(Objects.requireNonNull(this.archives.get(id), "No such backup: " + id));
		this.save(archive);
		return archive;
	}
	
	private synchronized void save(@NonNull BackupArchive archive) {
		this.archives.put(archive.id(), archive);
		Path file = this.directory.resolve(archive.id() + ".json");
		Path temporary = this.directory.resolve(archive.id() + ".json.new");
		try {
			Files.write(temporary, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(archive));
			Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (IOException e) {
			LOGGER.error("Failed to store the state of the backup {}", archive.id(), e);
		}
	}

	/**
	 * The archives, the newest first.<br>
	 */
	@NonNull
	public List<BackupArchive> list() {
		return this.archives.values().stream().sorted(Comparator.comparing(BackupArchive::createdAt).reversed().thenComparing(BackupArchive::id, Comparator.reverseOrder())).toList();
	}

	@Nullable
	public BackupArchive get(@NonNull String id) {
		return this.archives.get(id);
	}

	/**
	 * The progress of the running or queued operation of an archive, null if none runs.<br>
	 */
	public Progress.@Nullable Snapshot progress(@NonNull String id) {
		Progress progress = this.progress.get(id);
		return progress == null ? null : progress.snapshot();
	}

	@NonNull
	private BackupArchive require(@NonNull String id) {
		BackupArchive archive = ID_PATTERN.matcher(id).matches() ? this.archives.get(id) : null;
		if (archive == null) {
			throw HttpError.notFound("No such backup: " + id);
		}
		return archive;
	}

	/**
	 * The file of a completed archive.<br>
	 *
	 * @throws HttpError 404 if there is no such archive, 409 if it is not completed
	 */
	@NonNull
	public Path file(@NonNull String id) {
		BackupArchive archive = this.require(id);
		if (!BackupArchive.COMPLETED.equals(archive.status())) {
			throw HttpError.conflict("The backup " + id + " is " + archive.status());
		}
		return this.archiveFile(id);
	}

	/**
	 * Deletes an archive.<br>
	 *
	 * @throws HttpError 404 if there is no such archive, 409 while it is exported or imported
	 */
	public synchronized void delete(@NonNull String id) throws IOException {
		BackupArchive archive = this.require(id);
		if (archive.busy()) {
			throw HttpError.conflict("The backup " + id + " is in use by an export or an import");
		}
		Files.deleteIfExists(this.archiveFile(id));
		Files.deleteIfExists(this.directory.resolve(id + ".json"));
		this.archives.remove(id);
	}
	//endregion

	//region Export
	/**
	 * Validates an export and queues it, the archive is written in the background.<br>
	 *
	 * @throws HttpError 400 if the request is invalid
	 */
	@NonNull
	public BackupArchive export(@NonNull ExportRequest request, @NonNull String actor) {
		return this.export(request, actor, BackupArchive.EXPORT, null);
	}

	@NonNull
	private BackupArchive export(@NonNull ExportRequest request, @NonNull String actor, @NonNull String origin, @Nullable CompletableFuture<BackupArchive> done) {
		if (!BackupManifest.FULL.equals(request.kind()) && !BackupManifest.REPOSITORIES.equals(request.kind())) {
			throw HttpError.badRequest("kind must be full or repositories");
		}
		if (!request.full() && request.repositories().isEmpty()) {
			throw HttpError.badRequest("Select at least one repository");
		}
		if (request.passphrase() != null && request.passphrase().length() < ServerConfig.MIN_BACKUP_PASSPHRASE_LENGTH) {
			throw HttpError.badRequest("The passphrase must have at least " + ServerConfig.MIN_BACKUP_PASSPHRASE_LENGTH + " characters");
		}
		if (request.full() && request.passphrase() == null && !request.confirmUnencrypted()) {
			throw HttpError.badRequest("A full backup carries the password pepper, the signing keys and the upstream passwords, encrypt it with a passphrase or confirm that it is written unencrypted");
		}
		if (this.closed) {
			throw HttpError.of(503, "The server is stopping");
		}
		String id = newId();
		BackupArchive archive = new BackupArchive(id, origin, BackupArchive.QUEUED, Instant.now(), actor, null, 0, request.passphrase() != null, request.kind(), request.repositories(),
			request.options(), null, null, List.of(), null, null);
		this.save(archive);
		this.progress.put(id, new Progress());
		this.executor.execute(() -> {
			BackupArchive result = this.runExport(id, request, actor);
			if (done != null) {
				done.complete(result);
			}
		});
		return archive;
	}

	@NonNull
	private BackupArchive runExport(@NonNull String id, @NonNull ExportRequest request, @NonNull String actor) {
		Progress progress = this.progress.computeIfAbsent(id, _ -> new Progress());
		this.update(id, archive -> archive.withStatus(BackupArchive.RUNNING, null, 0, null, null, List.of()));
		Warnings warnings = new Warnings();
		BackupArchive archive;
		Path part = this.partFile(id);
		try {
			BackupManifest manifest = this.exporter.export(request, actor, part, this.workDirectory(id), progress, warnings, () -> this.closed);
			Files.move(part, this.archiveFile(id), StandardCopyOption.ATOMIC_MOVE);
			long size = Files.size(this.archiveFile(id));
			archive = this.update(id, current -> current.withStatus(BackupArchive.COMPLETED, Instant.now(), size, manifest, null, warnings.list()));
			this.audit.record(actor.equals(BackupArchive.SCHEDULE) ? null : actor, AuditService.BACKUP_EXPORT, null, id,
				null, "completed: " + (request.full() ? "full backup" : "repositories " + String.join(", ", request.repositories())) + ", " + archive.size() + " bytes");
		} catch (Throwable e) {
			LOGGER.error("The backup {} failed", id, e);
			try {
				Files.deleteIfExists(part);
			} catch (IOException ignored) {}
			archive = this.update(id, current -> current.withStatus(BackupArchive.FAILED, Instant.now(), 0, null, message(e), warnings.list()));
		} finally {
			this.progress.remove(id);
		}
		return archive;
	}
	//endregion

	/**
	 * The space an export would need and the free space of the backup directory, so an administrator sees before the start whether it fits.<br>
	 *
	 * @throws HttpError 400 if a requested repository does not exist
	 */
	@NonNull
	public Estimate estimate(@NonNull ExportRequest request) throws Exception {
		long[] blobs;
		try {
			blobs = this.exporter.estimate(request);
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest(message(e));
		}
		long free = Math.max(0, Files.getFileStore(this.directory).getUsableSpace() - BackupExporter.SPACE_RESERVE);
		return new Estimate(blobs[0], blobs[1], free);
	}

	/**
	 * @param blobs The number of blobs the export would write
	 * @param blobBytes Their size, the rows add little to it
	 * @param freeBytes The bytes available on the disk of the backup directory, the reserve that is always kept free already subtracted
	 */
	public record Estimate(long blobs, long blobBytes, long freeBytes) {}
	//endregion

	//region Upload
	/**
	 * Stores an uploaded archive in the backup directory, the content is streamed to disk.<br>
	 * <p>
	 *     The maximum upload size of artifacts does not apply, a backup is larger than any of its artifacts, the free space of the disk is the limit instead.
	 *     An archive that is not encrypted is checked right away by reading its manifest, an encrypted one when it is inspected or imported with its passphrase.
	 * </p>
	 *
	 * @param length The declared length of the body, -1 if unknown
	 * @throws HttpError 400 if the upload is no archive, 507 if it does not fit on the disk
	 */
	@NonNull
	public BackupArchive upload(@NonNull InputStream input, long length, @NonNull String actor) throws IOException {
		long usable = Files.getFileStore(this.directory).getUsableSpace();
		if (length > 0 && length > usable - UPLOAD_RESERVE) {
			throw HttpError.of(507, "The archive of " + length + " bytes does not fit on the disk of the backup directory, " + Math.max(0, usable - UPLOAD_RESERVE) + " bytes are available");
		}
		String id = newId();
		Path part = this.partFile(id);
		try {
			// The declared length may be missing (a chunked upload), the copy stops once the reserve of the disk is reached
			try (OutputStream output = BackupExporter.createPrivateFile(part)) {
				copyBounded(input, output, usable - UPLOAD_RESERVE);
			}
			boolean encrypted = BackupCipher.isEncrypted(part.toFile());
			BackupManifest manifest = null;
			if (!encrypted) {
				try {
					manifest = BackupImporter.readManifest(part, null);
					BackupImporter.check(manifest);
				} catch (IOException | IllegalArgumentException e) {
					throw HttpError.badRequest("The upload is no archive this server can import: " + message(e));
				}
			}
			Files.move(part, this.archiveFile(id), StandardCopyOption.ATOMIC_MOVE);
			BackupArchive archive = new BackupArchive(id, BackupArchive.UPLOAD, BackupArchive.COMPLETED, Instant.now(), actor, Instant.now(), Files.size(this.archiveFile(id)), encrypted,
				manifest == null ? null : manifest.kind(), List.of(), null, manifest, null, List.of(), null, null);
			this.save(archive);
			return archive;
		} finally {
			Files.deleteIfExists(part);
		}
	}

	/**
	 * Copies an upload of unknown length, the copy stops as soon as more than the available bytes arrived, so a body without end can not fill the disk.<br>
	 *
	 * @param available The bytes that may be written
	 * @return The number of bytes copied
	 * @throws HttpError 507 once the input exceeds the available bytes
	 */
	static long copyBounded(@NonNull InputStream input, @NonNull OutputStream output, long available) throws IOException {
		byte[] buffer = new byte[64 * 1024];
		long written = 0;
		int read;
		while ((read = input.read(buffer)) != -1) {
			written += read;
			if (written > available) {
				throw HttpError.of(507, "The archive does not fit on the disk of the backup directory, " + Math.max(0, available) + " bytes are available");
			}
			output.write(buffer, 0, read);
		}
		return written;
	}

	/**
	 * Reads the manifest of an archive with its passphrase and keeps it with the archive, so an encrypted upload shows its repositories.<br>
	 *
	 * @throws HttpError 400 if the passphrase is missing or wrong or the archive can not be read
	 */
	@NonNull
	public BackupArchive inspect(@NonNull String id, @Nullable String passphrase) {
		// The key derivation of an encrypted archive may take seconds, it runs outside the monitor that orders the changes of the archives
		Path file = this.file(id);
		BackupManifest manifest;
		try {
			manifest = BackupImporter.readManifest(file, passphrase);
		} catch (IOException | IllegalArgumentException e) {
			throw HttpError.badRequest(message(e));
		}
		return this.update(id, archive -> archive.withManifest(manifest));
	}
	//endregion

	//region Import
	/**
	 * Validates an import and queues it, the archive is imported in the background.<br>
	 *
	 * @throws HttpError 400 if the request is invalid, 404 if there is no such archive, 409 if the archive is not completed or in use
	 */
	@NonNull
	public synchronized BackupArchive startImport(@NonNull String id, @NonNull ImportRequest request, @NonNull String actor) {
		BackupArchive archive = this.require(id);
		if (!BackupArchive.COMPLETED.equals(archive.status())) {
			throw HttpError.conflict("The backup " + id + " is " + archive.status());
		}
		if (archive.busy()) {
			throw HttpError.conflict("The backup " + id + " is already being imported");
		}
		if (this.archives.values().stream().anyMatch(other -> other.lastImport() != null && (BackupArchive.QUEUED.equals(other.lastImport().status()) || BackupArchive.RUNNING.equals(other.lastImport().status())))) {
			throw HttpError.conflict("Another import is queued or running, start this one after it ended");
		}
		if (!BackupManifest.FULL.equals(request.mode()) && !BackupManifest.REPOSITORIES.equals(request.mode())) {
			throw HttpError.badRequest("mode must be full or repositories");
		}
		if (!ImportRequest.CONFLICTS.contains(request.conflict())) {
			throw HttpError.badRequest("conflict must be one of " + String.join(", ", ImportRequest.CONFLICTS));
		}
		if (archive.encrypted() && (request.passphrase() == null || request.passphrase().isEmpty())) {
			throw HttpError.badRequest("The backup is encrypted, the passphrase is required");
		}
		if (BackupManifest.FULL.equals(request.mode()) && archive.manifest() != null && !archive.manifest().full()) {
			throw HttpError.badRequest("Only a full backup restores the instance, import the repositories of this archive instead");
		}
		if (this.closed) {
			throw HttpError.of(503, "The server is stopping");
		}
		ImportReport queued = new ImportReport(BackupArchive.QUEUED, request.mode(), BackupManifest.FULL.equals(request.mode()) ? null : request.conflict(), Instant.now(), actor, null,
			List.of(), Map.of(), 0, 0, List.of(), null);
		BackupArchive result = archive.withImport(queued);
		this.save(result);
		this.progress.put(id, new Progress());
		this.executor.execute(() -> this.runImport(id, request, actor));
		return result;
	}

	private void runImport(@NonNull String id, @NonNull ImportRequest request, @NonNull String actor) {
		Progress progress = this.progress.computeIfAbsent(id, _ -> new Progress());
		ImportReport queued = Objects.requireNonNull(Objects.requireNonNull(this.archives.get(id)).lastImport());
		this.update(id, archive -> archive.withImport(new ImportReport(BackupArchive.RUNNING, queued.mode(), queued.conflict(), Instant.now(), actor, null,
			List.of(), Map.of(), 0, 0, List.of(), null)));
		Instant started = Instant.now();
		Warnings warnings = new Warnings();
		ImportReport report;
		try {
			BackupImporter.Result result = this.importer.run(this.archiveFile(id), request, actor, progress, warnings, () -> this.closed);
			report = new ImportReport(BackupArchive.COMPLETED, queued.mode(), queued.conflict(), started, actor, Instant.now(), result.repositories(), result.rows(), result.blobs(),
				result.blobsPresent(), warnings.list(), null);
			this.update(id, archive -> archive.manifest() == null ? archive.withManifest(result.manifest()) : archive);
			StringBuilder detail = new StringBuilder(BackupManifest.FULL.equals(request.mode()) ? "restored the instance" : "imported");
			for (ImportReport.Outcome repository : result.repositories()) {
				detail.append(", ").append(repository.name()).append(' ').append(repository.action()).append(repository.target() == null || repository.target().equals(repository.name()) ? ""
					: " as " + repository.target());
			}
			this.audit.record(actor, AuditService.BACKUP_IMPORT, null, id, null, detail.toString());
		} catch (Throwable e) {
			LOGGER.error("The import of the backup {} failed", id, e);
			report = new ImportReport(BackupArchive.FAILED, queued.mode(), queued.conflict(), started, actor, Instant.now(), List.of(), Map.of(), 0, 0, warnings.list(), message(e));
			this.audit.record(actor, AuditService.BACKUP_IMPORT, null, id, null, "failed: " + message(e));
		} finally {
			this.progress.remove(id);
		}
		ImportReport finished = report;
		this.update(id, archive -> archive.withImport(finished));
	}
	//endregion

	//region Verification
	/**
	 * Queues a verification of an archive, which reads the whole archive without importing it.<br>
	 *
	 * @throws HttpError 400 if the archive is encrypted and no passphrase is given, 404 if there is no such archive, 409 if the archive is not completed or in use
	 */
	@NonNull
	public synchronized BackupArchive startVerify(@NonNull String id, @Nullable String passphrase, @NonNull String actor) {
		BackupArchive archive = this.require(id);
		if (!BackupArchive.COMPLETED.equals(archive.status())) {
			throw HttpError.conflict("The backup " + id + " is " + archive.status());
		}
		if (archive.busy()) {
			throw HttpError.conflict("The backup " + id + " is in use by an export, an import or a verification");
		}
		if (archive.encrypted() && (passphrase == null || passphrase.isEmpty())) {
			throw HttpError.badRequest("The backup is encrypted, the passphrase is required");
		}
		if (this.closed) {
			throw HttpError.of(503, "The server is stopping");
		}
		Instant started = Instant.now();
		BackupArchive result = archive.withVerification(new Verification(BackupArchive.QUEUED, started, actor, null, 0, 0, null));
		this.save(result);
		this.progress.put(id, new Progress());
		this.executor.execute(() -> this.runVerify(id, passphrase, actor, started));
		return result;
	}

	private void runVerify(@NonNull String id, @Nullable String passphrase, @NonNull String actor, @NonNull Instant started) {
		Progress progress = this.progress.computeIfAbsent(id, _ -> new Progress());
		this.update(id, archive -> archive.withVerification(new Verification(BackupArchive.RUNNING, started, actor, null, 0, 0, null)));
		Verification verification;
		try {
			BackupVerifier.Result result = BackupVerifier.verify(this.archiveFile(id), passphrase, progress, () -> this.closed);
			verification = new Verification(BackupArchive.COMPLETED, started, actor, Instant.now(), result.blobs(), result.rows(), null);
			this.update(id, archive -> archive.manifest() == null ? archive.withManifest(result.manifest()) : archive);
		} catch (Throwable e) {
			LOGGER.warn("The verification of the backup {} failed", id, e);
			verification = new Verification(BackupArchive.FAILED, started, actor, Instant.now(), 0, 0, message(e));
		} finally {
			this.progress.remove(id);
		}
		Verification finished = verification;
		this.update(id, archive -> archive.withVerification(finished));
		this.audit.record(actor, AuditService.BACKUP_VERIFY, null, id, null, finished.error() == null ? "intact: " + finished.blobs() + " blobs, " + finished.rows() + " rows" : "damaged: " + finished.error());
	}
	//endregion

	//region Scheduled backups
	/**
	 * The job that writes a backup into the backup directory and deletes the oldest scheduled backups, disabled by default because a backup of a large instance needs as much disk as the instance.<br>
	 */
	@NonNull
	public JobDefinition job() {
		return JobDefinition.builder(JOB, "Scheduled backup", this::scheduled)
			.description("Writes a backup into the backup directory and deletes the oldest scheduled backups beyond the number to keep. What it contains is set on the page of the automatic backups")
			.interval(Duration.ofDays(1))
			.enabled(false)
			.build();
	}

	@NonNull
	private String scheduled(@NonNull JobContext context) throws Exception {
		List<String> repositories = parseRepositories(context.setting(REPOSITORIES));
		BackupOptions options = new BackupOptions(Boolean.TRUE.equals(context.setting(AUDIT)), Boolean.TRUE.equals(context.setting(STATISTICS)), Boolean.TRUE.equals(context.setting(CACHE)), true);
		// The schedule was enabled by an administrator, an unencrypted full backup is written then but reported in the summary of every run
		ExportRequest request = new ExportRequest(repositories.isEmpty() ? BackupManifest.FULL : BackupManifest.REPOSITORIES, repositories, options, this.config.backupPassphrase(), true);
		CompletableFuture<BackupArchive> done = new CompletableFuture<>();
		// A run started by hand is recorded with its administrator, a run of the schedule as schedule
		String actor = JobScheduler.SCHEDULE_TRIGGER.equals(context.trigger()) ? BackupArchive.SCHEDULE : context.trigger();
		BackupArchive queued = this.export(request, actor, BackupArchive.SCHEDULE, done);
		BackupArchive archive;
		try {
			archive = done.get();
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new InterruptedException("The scheduled backup " + queued.id() + " was interrupted");
		}
		if (!BackupArchive.COMPLETED.equals(archive.status())) {
			throw new IllegalStateException("The scheduled backup " + archive.id() + " failed: " + archive.error());
		}
		int deleted = this.prune(Objects.requireNonNullElse(context.setting(KEEP), 7L));
		return "Wrote the " + (request.full() ? "full backup" : "backup of " + String.join(", ", repositories)) + " " + archive.id() + " of " + archive.size() + " bytes"
			+ (archive.encrypted() ? ", encrypted" : ", WARNING: not encrypted, it carries " + (request.full() ? "every secret of the instance" : "the content of the repositories")
				+ ", set " + EnvKeys.BACKUP_PASSPHRASE + " to encrypt the scheduled backups")
			+ (deleted > 0 ? ", deleted " + deleted + " older scheduled backups" : "");
	}

	/**
	 * Deletes the scheduled backups beyond the newest kept ones, failed scheduled backups older than the newest kept one are deleted as well.<br>
	 *
	 * @return The number of deleted backups
	 */
	int prune(long keep) {
		List<BackupArchive> scheduled = this.list().stream().filter(archive -> BackupArchive.SCHEDULE.equals(archive.origin()) && !archive.busy()).toList();
		List<BackupArchive> completed = scheduled.stream().filter(archive -> BackupArchive.COMPLETED.equals(archive.status())).toList();
		if (completed.size() <= keep) {
			return 0;
		}
		Instant oldestKept = completed.get((int) keep - 1).createdAt();
		int deleted = 0;
		for (BackupArchive archive : scheduled) {
			if (archive.createdAt().isBefore(oldestKept)) {
				try {
					this.delete(archive.id());
					deleted++;
				} catch (IOException | HttpError e) {
					LOGGER.warn("Failed to delete the scheduled backup {}", archive.id(), e);
				}
			}
		}
		return deleted;
	}
	//endregion

	@Override
	public void close() {
		this.closed = true;
		this.executor.shutdownNow();
	}
}
