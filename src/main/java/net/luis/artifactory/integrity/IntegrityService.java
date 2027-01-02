package net.luis.artifactory.integrity;

import net.luis.artifactory.database.Conditions;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.scheduler.JobContext;
import net.luis.artifactory.scheduler.JobDefinition;
import net.luis.artifactory.settings.RepositoryScope;
import net.luis.artifactory.settings.RepositorySettingsService;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingsService;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.SqlProvider;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import net.luis.utils.io.database.expression.SqlExpression;
import net.luis.utils.io.database.type.SqlTypes;
import net.luis.utils.io.database.type.parameter.SqlParameter;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;

import static net.luis.artifactory.database.Tables.*;

/**
 * Verifies the stored blobs against the digest and the size of the files that reference them and keeps the problems it finds.<br>
 * <p>
 *     A run reads the blobs of the repositories the job is enabled for, the least recently verified first, until it read all blobs that were not verified
 *     within {@link #REVERIFY} or its time budget is used up. The time of the last verification is stored per blob, so the next run continues where
 *     the previous one stopped without storing a cursor, and a blob that a new upload added is verified first because it was never verified.
 *     Reading is limited to {@link #RATE}, so a run on a large storage does not saturate the disk that also serves the downloads.
 * </p>
 * <p>
 *     A blob is shared by every file with the same content, a damaged blob is a problem of each of these files. Blobs that no file references
 *     are deleted by the maintenance job and are not verified.
 * </p>
 */
public class IntegrityService {

	private static final Logger LOGGER = LoggerFactory.getLogger(IntegrityService.class);
	public static final String JOB = "integrity";
	public static final String GROUP = "Storage integrity";
	public static final String MISSING = "missing";
	public static final String UNREADABLE = "unreadable";
	public static final String SIZE = "size";
	public static final String DIGEST = "digest";
	public static final List<String> KINDS = List.of(MISSING, UNREADABLE, SIZE, DIGEST);
	public static final String VERIFY = "verify";
	public static final String REFETCH = "refetch";
	public static final String DELETE = "delete";
	public static final List<String> ACTIONS = List.of(VERIFY, REFETCH, DELETE);
	/**
	 * The most problems one bulk repair handles, a verification reads the whole file, so a larger batch would keep the request open too long.<br>
	 */
	public static final int MAX_BULK_REPAIR = 100;
	public static final Setting<Long> TIME_BUDGET = Setting.number("integrity.time-budget", GROUP, "Time budget per run",
		"Minutes one run of the integrity check reads blobs, the next run continues with the blobs that were verified least recently", 30L, 1, 24 * 60, "minutes");
	public static final Setting<Long> RATE = Setting.number("integrity.max-rate", GROUP, "Read rate per second",
		"Bytes per second the integrity check reads at most, 0 for no limit", 64L * 1024 * 1024, 0, Long.MAX_VALUE, "bytes");
	public static final Setting<Long> REVERIFY = Setting.number("integrity.reverify-days", GROUP, "Verify again after",
		"Days after which a verified blob is read again", 30L, 1, 3650, "days");
	/**
	 * Whether a remote repository fetches a damaged cached file from its upstream again as soon as the check found it.<br>
	 */
	public static final Setting<Boolean> REPAIR = Setting.flag("integrity.repair", GROUP, "Repair cached files",
		"Fetch a damaged or missing cached file from the upstream again as soon as the integrity check found it", true);
	private static final int BATCH = 200;
	private static final int BUFFER = 1024 * 1024;
	private final SqlDatabase database;
	private final PackageService packages;
	private final ArtifactService artifacts;
	private final RepositoryService repositories;
	private final ProxyService proxy;
	private final AuditService audit;
	private final WebhookService webhooks;
	private final RepositorySettingsService repositorySettings;
	private final SettingsService settings;

	public IntegrityService(@NonNull SqlDatabase database, @NonNull ArtifactService artifacts, @NonNull PackageService packages, @NonNull RepositoryService repositories, @NonNull ProxyService proxy,
							@NonNull AuditService audit, @NonNull WebhookService webhooks, @NonNull SettingsService settings, @NonNull RepositorySettingsService repositorySettings) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.artifacts = Objects.requireNonNull(artifacts, "Artifact service must not be null");
		this.packages = Objects.requireNonNull(packages, "Package service must not be null");
		this.repositories = Objects.requireNonNull(repositories, "Repository service must not be null");
		this.proxy = Objects.requireNonNull(proxy, "Proxy service must not be null");
		this.audit = Objects.requireNonNull(audit, "Audit service must not be null");
		this.webhooks = Objects.requireNonNull(webhooks, "Webhook service must not be null");
		this.repositorySettings = Objects.requireNonNull(repositorySettings, "Repository settings must not be null");
		this.settings = Objects.requireNonNull(settings, "Settings must not be null");
		settings.register(TIME_BUDGET);
		settings.register(RATE);
		settings.register(REVERIFY);
	}

	@NonNull
	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Missing digest algorithm SHA-256", e);
		}
	}

	@NonNull
	private static SqlCondition problemCondition(@NonNull String repository, @NonNull String path) {
		return SqlCondition.allOf(Sql.equalTo(PROBLEM_REPOSITORY, repository), Sql.equalTo(PROBLEM_PATH, path));
	}

	/**
	 * The problem of a file with a blob of the given state, null if the file is fine.<br>
	 */
	@Nullable
	static String kindOf(@NonNull FileEntity file, @NonNull String status, @Nullable Long size, @Nullable String actualSha256) {
		return switch (status) {
			case MISSING -> MISSING;
			case UNREADABLE -> UNREADABLE;
			default -> {
				if (size == null || size != file.size()) {
					yield SIZE;
				}
				yield actualSha256 != null && !actualSha256.equals(file.sha256()) ? DIGEST : null;
			}
		};
	}

	/**
	 * Reads a blob with the throttle and returns its SHA-256.<br>
	 *
	 * @throws InterruptedException If the run was cancelled while reading
	 */
	@NonNull
	static String hash(@NonNull Path path, @NonNull Throttle throttle, @NonNull BooleanSupplier cancelled) throws IOException, InterruptedException {
		return hash(Files.newInputStream(path), throttle, cancelled).sha256();
	}
	
	/**
	 * Reads the content of a blob with the throttle and returns its SHA-256 and its size, the stream is closed.<br>
	 * The content is read from its storage location, which may be a remote one, so the size is counted while reading instead of asked for beforehand.<br>
	 *
	 * @throws InterruptedException If the run was cancelled while reading
	 */
	@NonNull
	static Hashed hash(@NonNull InputStream content, @NonNull Throttle throttle, @NonNull BooleanSupplier cancelled) throws IOException, InterruptedException {
		MessageDigest digest = sha256();
		long size = 0;
		try (InputStream input = content) {
			byte[] buffer = new byte[BUFFER];
			int read;
			while ((read = input.read(buffer)) != -1) {
				digest.update(buffer, 0, read);
				size += read;
				throttle.acquire(read);
				if (cancelled.getAsBoolean()) {
					throw new InterruptedException("The integrity check was cancelled");
				}
			}
		}
		return new Hashed(HexFormat.of().formatHex(digest.digest()), size);
	}
	
	/**
	 * The digest and the size of the content of a blob as it was read.<br>
	 */
	record Hashed(@NonNull String sha256, long size) {}

	/**
	 * The job that verifies the blobs, disabled by default because reading every blob of a large storage again costs disk bandwidth.<br>
	 */
	@NonNull
	public JobDefinition job() {
		return JobDefinition.builder(JOB, GROUP, this::run)
			.description("Reads the stored files again and compares them with their checksum and size, the least recently checked first. Damaged files are listed on the storage integrity page")
			.interval(Duration.ofHours(1))
			.enabled(false)
			.perRepository(true)
			// A virtual repository stores nothing, its members are verified themselves
			.appliesTo(RepositoryScope.of(RepositoryClass.LOCAL, RepositoryClass.REMOTE))
			.repositorySetting(REPAIR, RepositoryScope.of(RepositoryClass.REMOTE))
			.build();
	}

	@NonNull
	private String run(@NonNull JobContext context) throws Exception {
		List<RepositoryEntity> enabled = context.repositories();
		if (enabled.isEmpty()) {
			return "No repository has the integrity check enabled";
		}
		String[] ids = enabled.stream().map(RepositoryEntity::id).toArray(String[]::new);
		Instant start = Instant.now();
		Instant deadline = start.plus(Duration.ofMinutes(Objects.requireNonNullElse(context.setting(TIME_BUDGET), 30L)));
		Instant cutoff = start.minus(Duration.ofDays(Objects.requireNonNullElse(context.setting(REVERIFY), 30L)));
		Throttle throttle = new Throttle(Objects.requireNonNullElse(context.setting(RATE), 0L));
		Summary summary = new Summary();
		Set<String> seen = new HashSet<>();
		boolean complete = false;
		run:
		while (!context.cancelled() && Instant.now().isBefore(deadline)) {
			List<String> batch = this.due(ids, cutoff, BATCH).stream().filter(seen::add).toList();
			if (batch.isEmpty()) {
				complete = true;
				break;
			}
			for (String digest : batch) {
				if (context.cancelled() || !Instant.now().isBefore(deadline)) {
					break run;
				}
				try {
					summary.add(this.verify(digest, ids, throttle, context::cancelled, true));
				} catch (InterruptedException e) {
					break run;
				}
			}
		}
		long open = this.count(null, null, null);
		StringBuilder text = new StringBuilder("Verified ").append(summary.blobs).append(" blobs (").append(summary.bytes(throttle)).append(" bytes) of ").append(ids.length)
			.append(ids.length == 1 ? " repository" : " repositories").append(", found ").append(summary.found).append(" new problems, ")
			.append(summary.resolved).append(" problems are resolved, ").append(summary.repaired).append(" files were repaired, ").append(open).append(" problems are open");
		if (!complete) {
			text.append(", ").append(this.remaining(ids, cutoff)).append(" blobs are left for the next run");
		}
		return text.toString();
	}

	/**
	 * The digests of the blobs of the repositories that were not verified since the cutoff, the least recently verified first.<br>
	 */
	@NonNull
	List<String> due(String @NonNull [] repositories, @NonNull Instant cutoff, int limit) throws SqlException {
		SqlExpression<Instant> checked = Sql.min(Sql.coalesce(BLOB_CHECK_CHECKED_AT, Sql.of(Instant.EPOCH, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)))));
		return this.database.from(FILES).select(FILE_SHA256, checked)
			.leftJoin(BLOB_CHECKS, Sql.equalTo(BLOB_CHECK_SHA256, FILE_SHA256))
			.where(SqlCondition.allOf(Sql.in(FILE_REPOSITORY, repositories), SqlCondition.anyOf(Sql.isNull(BLOB_CHECK_CHECKED_AT), Sql.before(BLOB_CHECK_CHECKED_AT, cutoff))))
			.groupBy(FILE_SHA256)
			.orderBy(checked.ascending(), FILE_SHA256.ascending())
			.limit(limit)
			.fetch().stream().map(row -> row.first()).toList();
	}

	/**
	 * How much of the stored content of the repositories the check covers: the files, those verified within {@link #REVERIFY} and the open problems of all repositories.<br>
	 * The files are counted by their content, a blob stored in several repositories is read once and counts once.<br>
	 *
	 * @param repositories The repositories the check is switched on for
	 */
	@NonNull
	public Coverage coverage(@NonNull List<String> repositories) throws SqlException {
		long days = Objects.requireNonNullElse(this.settings.get(REVERIFY), 30L);
		String[] names = repositories.toArray(String[]::new);
		long files = 0;
		long due = 0;
		if (names.length > 0) {
			Long count = this.database.from(FILES).select(Sql.count(FILE_SHA256, true)).where(Sql.in(FILE_REPOSITORY, names)).fetchOneOrNull();
			files = count == null ? 0 : count;
			due = this.remaining(names, Instant.now().minus(Duration.ofDays(days)));
		}
		return new Coverage(names.length, files, Math.max(0, files - due), this.count(null, null, null), days);
	}

	/**
	 * The number of blobs of the repositories that were not verified since the cutoff.<br>
	 */
	long remaining(String @NonNull [] repositories, @NonNull Instant cutoff) throws SqlException {
		Long count = this.database.from(FILES).select(Sql.count(FILE_SHA256, true))
			.leftJoin(BLOB_CHECKS, Sql.equalTo(BLOB_CHECK_SHA256, FILE_SHA256))
			.where(SqlCondition.allOf(Sql.in(FILE_REPOSITORY, repositories), SqlCondition.anyOf(Sql.isNull(BLOB_CHECK_CHECKED_AT), Sql.before(BLOB_CHECK_CHECKED_AT, cutoff))))
			.fetchOneOrNull();
		return count == null ? 0 : count;
	}
	
	/**
	 * Verifies one blob and updates the problems of the files of the repositories that reference it.<br>
	 *
	 * @param repair Whether a new problem of a cached file is repaired right away if its repository has {@link #REPAIR}
	 * @throws InterruptedException If the run was cancelled while the blob was read, nothing is recorded then
	 */
	@NonNull
	Result verify(@NonNull String digest, String @NonNull [] repositories, @NonNull Throttle throttle, @NonNull BooleanSupplier cancelled, boolean repair) throws SqlException, InterruptedException {
		List<FileEntity> files = this.database.from(FILES).select().where(SqlCondition.allOf(Sql.equalTo(FILE_SHA256, digest), Sql.in(FILE_REPOSITORY, repositories))).fetch();
		if (files.isEmpty()) {
			return Result.NONE;
		}
		BlobStore blobs = this.artifacts.blobStore();
		String status;
		Long size = null;
		String actual = null;
		try {
			if (!blobs.exists(digest)) {
				status = MISSING;
			} else {
				// The blob is read from the storage location it is recorded in, a remote location has no cheaper way to tell its size
				Hashed hashed = hash(blobs.open(digest), throttle, cancelled);
				size = hashed.size();
				actual = hashed.sha256();
				status = actual.equals(digest) ? "ok" : "corrupt";
			}
		} catch (IOException | HttpError e) {
			// A blob in a storage location that can not be reached is reported like a blob that can not be read
			LOGGER.warn("Failed to read blob {} for the integrity check: {}", digest, e.getMessage());
			status = UNREADABLE;
			size = null;
			actual = null;
		}
		Instant now = Instant.now();
		BlobCheckEntity check = new BlobCheckEntity(digest, status, size, actual, now);
		this.database.inTransaction(transaction -> {
			transaction.from(BLOB_CHECKS).delete().where(Sql.equalTo(BLOB_CHECK_SHA256, digest)).execute();
			return transaction.from(BLOB_CHECKS).insert(check).execute();
		});
		int found = 0;
		int resolved = 0;
		int repaired = 0;
		for (FileEntity file : files) {
			String kind = kindOf(file, status, size, actual);
			IntegrityProblemEntity existing = this.database.from(INTEGRITY_PROBLEMS).select().where(problemCondition(file.repository(), file.path())).fetchOneOrNull();
			if (kind == null) {
				if (existing != null) {
					this.database.from(INTEGRITY_PROBLEMS).delete().where(problemCondition(file.repository(), file.path())).execute();
					resolved++;
				}
				continue;
			}
			boolean known = existing != null && existing.kind().equals(kind) && existing.sha256().equals(file.sha256());
			IntegrityProblemEntity problem = new IntegrityProblemEntity(file.repository(), file.path(), file.sha256(), kind, file.size(), size, actual,
				known ? existing.detectedAt() : now, now);
			this.database.inTransaction(transaction -> {
				transaction.from(INTEGRITY_PROBLEMS).delete().where(problemCondition(file.repository(), file.path())).execute();
				return transaction.from(INTEGRITY_PROBLEMS).insert(problem).execute();
			});
			if (known) {
				continue;
			}
			found++;
			this.announce(problem);
			if (repair && this.repairs(file.repository())) {
				try {
					String result = this.refetch(file);
					this.audit.record(null, AuditService.INTEGRITY_REPAIR, file.repository(), file.path(), null, REFETCH + ": " + result + " automatically");
					repaired++;
				} catch (HttpError | IOException e) {
					LOGGER.warn("Failed to repair {} of {} from its upstream: {}", file.path(), this.repositories.reference(file.repository()), e.getMessage());
				}
			}
		}
		return new Result(1, found, resolved, repaired);
	}

	/**
	 * Records a new problem in the audit log and fires {@code integrity.problem}.<br>
	 */
	private void announce(@NonNull IntegrityProblemEntity problem) {
		LOGGER.warn("Integrity check: {} of {} is {}", problem.path(), this.repositories.reference(problem.repository()), describe(problem));
		this.audit.record(null, AuditService.INTEGRITY_PROBLEM, problem.repository(), problem.path(), null, problem.kind() + ": " + describe(problem));
		ObjectNode details = Json.object();
		details.put("kind", problem.kind());
		details.put("sha256", problem.sha256());
		details.put("expectedSize", problem.expectedSize());
		if (problem.actualSize() != null) {
			details.put("actualSize", problem.actualSize());
		}
		if (problem.actualSha256() != null) {
			details.put("actualSha256", problem.actualSha256());
		}
		this.webhooks.dispatch(WebhookEvent.ofId(WebhookService.INTEGRITY_PROBLEM, problem.repository(), problem.path(), details));
	}

	/**
	 * What is wrong with a file, for the log and the audit log.<br>
	 */
	@NonNull
	static String describe(@NonNull IntegrityProblemEntity problem) {
		return switch (problem.kind()) {
			case MISSING -> "missing, the blob " + problem.sha256() + " does not exist";
			case UNREADABLE -> "unreadable, the blob " + problem.sha256() + " can not be read";
			case SIZE -> "damaged, the blob has " + problem.actualSize() + " bytes instead of " + problem.expectedSize();
			default -> "damaged, the content has the sha256 " + problem.actualSha256() + " instead of " + problem.sha256();
		};
	}

	private boolean repairs(@NonNull String repository) throws SqlException {
		return this.repositories.classOf(repository) == RepositoryClass.REMOTE && Boolean.TRUE.equals(this.repositorySettings.get(repository, REPAIR));
	}

	/**
	 * Replaces a cached file of a remote repository with the upstream copy.<br>
	 * Maven and generic repositories cache a file at its upstream path, it is fetched again: content with the digest of the file restores its blob,
	 * other content replaces the cached file, because the upstream decides the content of a cache. The cached files of the other formats are fetched
	 * through the metadata of their format, which only the format handler resolves, so the cached file is removed and the next request fetches it again
	 * with the checksum verification of its format.<br>
	 *
	 * @return {@code restored}, {@code replaced} or {@code evicted}
	 * @throws HttpError 400 if the repository is not remote, 502 if the upstream does not have the file
	 */
	@NonNull
	private String refetch(@NonNull FileEntity file) throws SqlException, IOException {
		RemoteConfigEntity remote = this.repositories.remoteConfig(file.repository());
		RepositoryEntity repository = this.repositories.byId(file.repository());
		if (remote == null || repository == null) {
			throw HttpError.badRequest("Only the cached files of a remote repository can be fetched again");
		}
		RepositoryType type = RepositoryType.byId(repository.type());
		if (type != RepositoryType.MAVEN && type != RepositoryType.GENERIC) {
			this.artifacts.deleteCached(file.repository(), file.path());
			this.database.from(INTEGRITY_PROBLEMS).delete().where(problemCondition(file.repository(), file.path())).execute();
			return "evicted";
		}
		ProxyService.Response response = this.proxy.open(remote, file.path());
		if (response == null) {
			throw HttpError.of(502, "The upstream of " + this.repositories.reference(file.repository()) + " does not have " + file.path());
		}
		StoredBlob blob;
		try (response) {
			blob = this.artifacts.blobStore().restore(response.body(), file.sha256());
		}
		String result;
		if (blob.sha256().equals(file.sha256()) && blob.size() == file.size()) {
			result = "restored";
		} else {
			this.artifacts.transaction(work -> this.artifacts.putCached(work, file.repository(), file.path(), blob, file.contentType(), file.packageName(), file.version(), file.metadata()));
			result = "replaced";
		}
		this.database.from(INTEGRITY_PROBLEMS).delete().where(problemCondition(file.repository(), file.path())).execute();
		this.database.from(BLOB_CHECKS).delete().where(Sql.equalTo(BLOB_CHECK_SHA256, file.sha256())).execute();
		return result;
	}

	/**
	 * Repairs a file by hand: verifies it again, fetches a cached file from the upstream again or deletes the file.<br>
	 *
	 * @param action {@link #VERIFY}, {@link #REFETCH} or {@link #DELETE}
	 * @return The problem of the file after the repair, null if it has none
	 * @throws HttpError 400 for an unknown action or an action that does not apply to the repository, 404 if the file does not exist
	 */
	@Nullable
	public IntegrityProblemEntity repair(@NonNull RepositoryEntity repository, @NonNull String path, @NonNull String action, @Nullable String actor, @Nullable String ip) throws Exception {
		if (!ACTIONS.contains(action)) {
			throw HttpError.badRequest("Unknown action '" + action + "', allowed: " + String.join(", ", ACTIONS));
		}
		FileEntity file = this.artifacts.get(repository.id(), path);
		if (file == null) {
			throw HttpError.notFound("No such file: " + path);
		}
		RepositoryClass kind = this.repositories.classOf(repository.id());
		String result;
		switch (action) {
			case VERIFY -> {
				this.verify(file.sha256(), new String[] { repository.id() }, new Throttle(0), () -> false, false);
				IntegrityProblemEntity problem = this.problem(repository.id(), path);
				result = problem == null ? "ok" : problem.kind();
			}
			case REFETCH -> {
				if (kind != RepositoryClass.REMOTE) {
					throw HttpError.badRequest("Only the cached files of a remote repository can be fetched again");
				}
				result = this.refetch(file);
			}
			default -> {
				boolean versionDeleted = this.artifacts.transaction(work -> {
					if (kind == RepositoryClass.REMOTE) {
						this.artifacts.deleteCached(work, repository.id(), path);
					} else {
						this.artifacts.delete(work, repository.id(), path);
					}
					return this.deleteEmptyVersion(work, file);
				});
				this.database.from(INTEGRITY_PROBLEMS).delete().where(problemCondition(repository.id(), path)).execute();
				result = versionDeleted ? "deleted with its version " + file.packageName() + " " + file.version() : "deleted";
			}
		}
		this.audit.record(actor, AuditService.INTEGRITY_REPAIR, repository.reference(), path, ip, action + ": " + result);
		FileEntity current = this.artifacts.get(repository.id(), path);
		if (current != null && REFETCH.equals(action)) {
			this.verify(current.sha256(), new String[] { repository.id() }, new Throttle(0), () -> false, false);
		}
		return this.problem(repository.id(), path);
	}

	/**
	 * Deletes the version of a deleted file with the tags that point to it once the version has no file left,
	 * an npm or NuGet version would otherwise keep its metadata and the clients would resolve a file that answers {@code 404}.<br>
	 *
	 * @return Whether the version was deleted
	 */
	private boolean deleteEmptyVersion(@NonNull UnitOfWork work, @NonNull FileEntity file) throws SqlException {
		if (file.packageName() == null || file.version() == null || !this.artifacts.listByVersion(work, file.repository(), file.packageName(), file.version()).isEmpty()) {
			return false;
		}
		boolean deleted = this.packages.delete(work, file.repository(), file.packageName(), file.version());
		for (Map.Entry<String, String> tag : this.packages.tags(work, file.repository(), file.packageName()).entrySet()) {
			if (tag.getValue().equals(file.version())) {
				this.packages.deleteTag(work, file.repository(), file.packageName(), tag.getKey());
			}
		}
		return deleted;
	}
	
	@Nullable
	public IntegrityProblemEntity problem(@NonNull String repository, @NonNull String path) throws SqlException {
		return this.database.from(INTEGRITY_PROBLEMS).select().where(problemCondition(repository, path)).fetchOneOrNull();
	}

	@NonNull
	private static SqlCondition listCondition(@Nullable String repository, @Nullable String kind, @Nullable String path) {
		// Only problems of files that still exist with the content the problem was found for, a replaced or deleted file has no problem any more
		List<SqlCondition> conditions = new ArrayList<>();
		conditions.add(Sql.isNull(FILE_PATH).not());
		if (repository != null && !repository.isBlank()) {
			conditions.add(Sql.equalTo(PROBLEM_REPOSITORY, repository));
		}
		if (kind != null && !kind.isBlank()) {
			conditions.add(Sql.equalTo(PROBLEM_KIND, kind));
		}
		if (path != null && !path.isBlank()) {
			conditions.add(Conditions.containsIgnoreCase(PROBLEM_PATH, path.strip()));
		}
		return SqlCondition.allOf(conditions);
	}

	@NonNull
	private SqlCondition fileJoin() {
		return SqlCondition.allOf(Sql.equalTo(FILE_REPOSITORY, PROBLEM_REPOSITORY), Sql.equalTo(FILE_PATH, PROBLEM_PATH), Sql.equalTo(FILE_SHA256, PROBLEM_SHA256));
	}

	/**
	 * Lists the open problems newest first, optionally of one repository, of one kind or whose path contains a text, ignoring the case.<br>
	 */
	@NonNull
	public List<IntegrityProblemEntity> problems(@Nullable String repository, @Nullable String kind, @Nullable String path, long offset, long limit) throws SqlException {
		var query = this.database.from(INTEGRITY_PROBLEMS).select().leftJoin(FILES, this.fileJoin()).where(listCondition(repository, kind, path))
			.orderBy(PROBLEM_DETECTED_AT.descending(), PROBLEM_REPOSITORY.ascending(), PROBLEM_PATH.ascending()).limit(limit);
		if (offset > 0) {
			query = query.offset(offset);
		}
		return query.fetch();
	}

	public long count(@Nullable String repository, @Nullable String kind, @Nullable String path) throws SqlException {
		return this.database.from(INTEGRITY_PROBLEMS).select().leftJoin(FILES, this.fileJoin()).where(listCondition(repository, kind, path)).count();
	}

	/**
	 * Repairs every listed problem with the same action, at most {@link #MAX_BULK_REPAIR} per call in the order of the list.<br>
	 * <p>
	 *     Only {@link #VERIFY} and {@link #REFETCH} are allowed, deleting many files at once is too easy to do by mistake.
	 *     A problem of a repository that is not remote is skipped by {@link #REFETCH}, a file that can not be repaired is counted and the others continue.
	 * </p>
	 *
	 * @return The number of repaired, still damaged, skipped and failed files and how many problems are left
	 * @throws HttpError 400 for an action that is not allowed
	 */
	@NonNull
	public BulkRepair repairAll(@Nullable String repository, @Nullable String kind, @Nullable String path, @NonNull String action, @Nullable String actor, @Nullable String ip) throws Exception {
		if (!VERIFY.equals(action) && !REFETCH.equals(action)) {
			throw HttpError.badRequest("Only " + VERIFY + " and " + REFETCH + " repair several files at once");
		}
		List<IntegrityProblemEntity> problems = this.problems(repository, kind, path, 0, MAX_BULK_REPAIR);
		int repaired = 0;
		int damaged = 0;
		int skipped = 0;
		int failed = 0;
		for (IntegrityProblemEntity problem : problems) {
			RepositoryEntity entity = this.repositories.byId(problem.repository());
			if (entity == null || REFETCH.equals(action) && this.repositories.classOf(problem.repository()) != RepositoryClass.REMOTE) {
				skipped++;
				continue;
			}
			try {
				if (this.repair(entity, problem.path(), action, actor, ip) == null) {
					repaired++;
				} else {
					damaged++;
				}
			} catch (Exception e) {
				LOGGER.warn("Failed to repair {} of {}", problem.path(), this.repositories.reference(problem.repository()), e);
				failed++;
			}
		}
		return new BulkRepair(repaired, damaged, skipped, failed, this.count(repository, kind, path));
	}

	/**
	 * How much of the stored content the integrity check covers.<br>
	 *
	 * @param repositories The number of repositories the check is switched on for
	 * @param files The distinct blobs of these repositories
	 * @param checked The blobs among them verified within the reverify interval
	 * @param problems The open problems of all repositories
	 * @param reverifyDays The days after which a verified blob is due again
	 */
	public record Coverage(int repositories, long files, long checked, long problems, long reverifyDays) {}

	/**
	 * The result of {@link #repairAll}.<br>
	 *
	 * @param repaired The files that are intact afterward
	 * @param damaged The files that are still damaged
	 * @param skipped The files the action does not apply to
	 * @param failed The files whose repair failed with an error, e.g. an unreachable upstream
	 * @param remaining The problems that are still listed
	 */
	public record BulkRepair(int repaired, int damaged, int skipped, int failed, long remaining) {}

	/**
	 * When a blob of the repository was verified last, null if none was verified yet.<br>
	 */
	@Nullable
	public Instant lastVerified(@NonNull String repository) throws SqlException {
		return this.database.from(FILES).select(Sql.max(BLOB_CHECK_CHECKED_AT))
			.innerJoin(BLOB_CHECKS, Sql.equalTo(BLOB_CHECK_SHA256, FILE_SHA256))
			.where(Sql.equalTo(FILE_REPOSITORY, repository)).fetchOneOrNull();
	}

	/**
	 * Deletes the problems of deleted or replaced files and the verifications of deleted blobs, run by the maintenance job.<br>
	 *
	 * @return The number of deleted rows
	 */
	public int prune() throws SqlException {
		int deleted = 0;
		var problems = this.database.from(INTEGRITY_PROBLEMS).select(PROBLEM_REPOSITORY, PROBLEM_PATH).leftJoin(FILES, this.fileJoin()).where(Sql.isNull(FILE_PATH)).fetch();
		for (var row : problems) {
			deleted += this.database.from(INTEGRITY_PROBLEMS).delete().where(problemCondition(row.first(), row.second())).execute();
		}
		var checks = this.database.from(BLOB_CHECKS).select(BLOB_CHECK_SHA256).leftJoin(FILES, Sql.equalTo(FILE_SHA256, BLOB_CHECK_SHA256)).where(Sql.isNull(FILE_PATH)).fetch();
		for (String digest : new LinkedHashSet<>(checks)) {
			deleted += this.database.from(BLOB_CHECKS).delete().where(Sql.equalTo(BLOB_CHECK_SHA256, digest)).execute();
		}
		return deleted;
	}

	/**
	 * Deletes the problems of a repository, in the transaction that deletes the repository.<br>
	 * The verifications of its blobs are kept, they belong to the content and other repositories may reference it.<br>
	 */
	public static void delete(@NonNull SqlProvider sql, @NonNull String repository) throws SqlException {
		sql.from(INTEGRITY_PROBLEMS).delete().where(Sql.equalTo(PROBLEM_REPOSITORY, repository)).execute();
	}

	/**
	 * What the verification of one blob changed.<br>
	 *
	 * @param blobs 1 if the blob was verified, 0 if no file of the repositories references it
	 */
	record Result(int blobs, int found, int resolved, int repaired) {

		static final Result NONE = new Result(0, 0, 0, 0);
	}

	private static final class Summary {

		private int blobs;
		private int found;
		private int resolved;
		private int repaired;

		private void add(@NonNull Result result) {
			this.blobs += result.blobs();
			this.found += result.found();
			this.resolved += result.resolved();
			this.repaired += result.repaired();
		}

		private long bytes(@NonNull Throttle throttle) {
			return throttle.bytes();
		}
	}
}
