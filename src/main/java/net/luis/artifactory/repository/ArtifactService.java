package net.luis.artifactory.repository;

import io.javalin.http.Context;
import net.luis.artifactory.database.Conditions;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.settings.RepositorySettingsService;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.utils.function.throwable.ThrowableFunction;
import net.luis.utils.io.database.*;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import net.luis.utils.io.database.expression.SqlExpression;
import net.luis.utils.io.database.type.SqlTypes;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.*;
import java.util.function.Predicate;

import static net.luis.artifactory.database.Tables.*;

/**
 * Stores and serves the files of all repositories, file contents live in the {@link BlobStore}.<br>
 */
public class ArtifactService {
	
	/**
	 * Maximum length of a file path, the length of the path column.<br>
	 */
	private static final int MAX_PATH_LENGTH = 1024;
	/**
	 * Marks a range header that is valid but can not be satisfied, answered with 416.<br>
	 */
	private static final long[] UNSATISFIABLE = new long[0];
	/**
	 * The creator of the cached files of remote repositories, they were not published by a user.<br>
	 */
	public static final String REMOTE_CACHE_CREATOR = "remote-cache";
	/**
	 * The maximum size of the files of a repository in bytes, unset for no limit.<br>
	 */
	public static final Setting<Long> MAX_SIZE = Setting.number("storage.max-size", "Storage", "Storage quota",
		"Maximum size of all files of the repository, including the cached files of a remote repository, empty for no limit", null, 1, Long.MAX_VALUE, "bytes");
	private final SqlDatabase database;
	private final BlobStore blobStore;
	private final WebhookService webhooks;
	private final AuditService audit;
	private final RepositorySettingsService repositorySettings;
	private final DownloadStatisticsService downloads;
	private final List<java.util.function.Consumer<FileEntity>> stored = new java.util.concurrent.CopyOnWriteArrayList<>();
	
	public ArtifactService(@NonNull SqlDatabase database, @NonNull BlobStore blobStore, @NonNull WebhookService webhooks, @NonNull AuditService audit, @NonNull RepositorySettingsService repositorySettings, @NonNull DownloadStatisticsService downloads) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.blobStore = Objects.requireNonNull(blobStore, "Blob store must not be null");
		this.webhooks = Objects.requireNonNull(webhooks, "Webhook service must not be null");
		this.audit = Objects.requireNonNull(audit, "Audit service must not be null");
		this.repositorySettings = Objects.requireNonNull(repositorySettings, "Repository settings must not be null");
		this.downloads = Objects.requireNonNull(downloads, "Download statistics must not be null");
		repositorySettings.register(MAX_SIZE);
	}
	
	@Nullable
	private static FileEntity get(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String path) throws SqlException {
		return sql.from(FILES).select().where(fileCondition(repository, path)).fetchOneOrNull();
	}
	
	@NonNull
	private static List<FileEntity> list(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String prefix, long offset, long limit) throws SqlException {
		var query = sql.from(FILES).select().where(prefixCondition(repository, prefix)).orderBy(FILE_PATH.ascending());
		if (offset > 0) {
			query = query.offset(offset);
		}
		if (limit < Long.MAX_VALUE) {
			query = query.limit(limit);
		}
		return query.fetch().stream().filter(file -> file.path().startsWith(prefix)).toList();
	}
	
	@NonNull
	private static List<FileEntity> listByVersion(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		return sql.from(FILES).select().where(versionCondition(repository, packageName, version)).fetch();
	}
	
	private static long usedSize(@NonNull SqlProvider sql, @NonNull String repository) throws SqlException {
		Long size = sql.from(FILES).select(Sql.sum(FILE_SIZE)).where(Sql.equalTo(FILE_REPOSITORY, repository)).fetchOneOrNull();
		return size == null ? 0 : size;
	}
	
	@NonNull
	private static SqlCondition fileCondition(@NonNull String repository, @NonNull String path) {
		return SqlCondition.allOf(Sql.equalTo(FILE_REPOSITORY, repository), Sql.equalTo(FILE_PATH, path));
	}
	
	@NonNull
	private static SqlCondition prefixCondition(@NonNull String repository, @NonNull String prefix) {
		if (prefix.isEmpty()) {
			return Sql.equalTo(FILE_REPOSITORY, repository);
		}
		return SqlCondition.allOf(Sql.equalTo(FILE_REPOSITORY, repository), Conditions.startsWith(FILE_PATH, prefix));
	}
	
	@NonNull
	private static SqlCondition versionCondition(@NonNull String repository, @NonNull String packageName, @NonNull String version) {
		return SqlCondition.allOf(Sql.equalTo(FILE_REPOSITORY, repository), Sql.equalTo(FILE_PACKAGE, packageName), Sql.equalTo(FILE_VERSION, version));
	}
	
	/**
	 * Parses a single byte range header.<br>
	 *
	 * @return The first and last byte of the range, null if the header is absent or unsupported (the full file is sent)
	 * and {@link #UNSATISFIABLE} if no byte of the range is inside the file
	 */
	private static long @Nullable [] parseRange(@Nullable String header, long size) {
		if (header == null || !header.startsWith("bytes=") || header.contains(",") || size == 0) {
			return null;
		}
		String spec = header.substring("bytes=".length()).strip();
		int dash = spec.indexOf('-');
		if (dash < 0) {
			return null;
		}
		try {
			String startText = spec.substring(0, dash).strip();
			String endText = spec.substring(dash + 1).strip();
			long start;
			long end;
			if (startText.isEmpty()) {
				long suffix = Long.parseLong(endText);
				if (suffix < 0) {
					return null;
				}
				if (suffix == 0) {
					return UNSATISFIABLE;
				}
				start = Math.max(0, size - suffix);
				end = size - 1;
			} else {
				start = Long.parseLong(startText);
				long last = endText.isEmpty() ? Long.MAX_VALUE : Long.parseLong(endText);
				if (start < 0 || last < start) {
					return null; // syntactically invalid, the header is ignored
				}
				if (start >= size) {
					return UNSATISFIABLE;
				}
				end = Math.min(last, size - 1);
			}
			return new long[] { start, end };
		} catch (NumberFormatException e) {
			return null;
		}
	}
	
	/**
	 * Builds the {@code filename} part of a {@code Content-Disposition} header, escaping it against header injection.<br>
	 */
	@NonNull
	private static String contentDispositionFilename(@NonNull String path) {
		String name = path.substring(path.lastIndexOf('/') + 1);
		StringBuilder ascii = new StringBuilder();
		for (int i = 0; i < name.length(); i++) {
			char c = name.charAt(i);
			ascii.append(c >= 0x20 && c < 0x7f && c != '"' && c != '\\' ? c : '_');
		}
		if (ascii.isEmpty()) {
			return "";
		}
		String encoded = java.net.URLEncoder.encode(name, java.nio.charset.StandardCharsets.UTF_8).replace("+", "%20");
		return "; filename=\"" + ascii + "\"; filename*=UTF-8''" + encoded;
	}
	
	/**
	 * Notifies the webhooks and records the change in the audit log once the transaction was committed.<br>
	 */
	private void changed(@NonNull UnitOfWork work, @NonNull String event, @NonNull String action, @NonNull String repository, @NonNull String target, @Nullable String packageName, @Nullable String actor) {
		work.afterCommit(() -> {
			this.webhooks.dispatch(WebhookEvent.of(event, repository, target).about(packageName).with("actor", actor));
			this.audit.record(actor, action, repository, target, null, null);
		});
	}
	
	/**
	 * Calls the listener with every stored file once the transaction that stored it was committed, e.g. to scan a version again whose files are uploaded one after the other.<br>
	 */
	public void onStored(java.util.function.@NonNull Consumer<FileEntity> listener) {
		this.stored.add(Objects.requireNonNull(listener, "Listener must not be null"));
	}
	
	@NonNull
	public BlobStore blobStore() {
		return this.blobStore;
	}
	
	/**
	 * The total size of the files of a repository, what its storage quota is compared with.<br>
	 */
	public long usedSize(@NonNull String repository) throws SqlException {
		return usedSize(this.database, repository);
	}
	
	/**
	 * Rejects a file of the given size that does not fit into the storage quota of the repository, the file stored at the path (if any) is replaced by it.<br>
	 * Used to reject an upload by its {@code Content-Length} before the body is read, {@link #put} checks the quota again with the real size.<br>
	 *
	 * @param size The size of the file, a negative size (unknown) is not checked
	 * @throws HttpError 507 if the quota would be exceeded
	 */
	public void requireQuota(@NonNull String repository, @Nullable String path, long size) throws SqlException {
		if (size < 0 || this.repositorySettings.get(repository, MAX_SIZE) == null) {
			return;
		}
		FileEntity replaced = path == null ? null : get(this.database, repository, path);
		this.requireQuota(this.database, repository, size, replaced == null ? 0 : replaced.size(), false);
	}
	
	/**
	 * Rejects a file that would make the files of the repository exceed its storage quota.<br>
	 *
	 * @param replaced The size of the file the new file replaces, 0 if it replaces none
	 * @param lock Whether the row of the repository is locked until the transaction ends, so concurrent uploads into the repository are checked one after another
	 *             and can not both see the same free space
	 * @throws HttpError 507 if the quota would be exceeded
	 */
	private void requireQuota(@NonNull SqlProvider sql, @NonNull String repository, long size, long replaced, boolean lock) throws SqlException {
		Long maxSize = this.repositorySettings.get(repository, MAX_SIZE);
		if (maxSize == null) {
			return;
		}
		if (lock) {
			sql.from(REPOSITORIES).select().where(Sql.equalTo(REPOSITORY_NAME, repository)).forUpdate().fetchOneOrNull();
		}
		long used = usedSize(sql, repository);
		if (used - replaced + size > maxSize) {
			throw HttpError.insufficientStorage(maxSize, used);
		}
	}
	
	/**
	 * Runs the action in one database transaction, the blobs of files removed by it are released and the actions registered
	 * for after the commit (e.g. webhooks) are run once the transaction was committed.<br>
	 */
	public <T> T transaction(@NonNull ThrowableFunction<UnitOfWork, T, SqlException> action) throws SqlException {
		List<FileEntity> removed = new ArrayList<>();
		List<Runnable> afterCommit = new ArrayList<>();
		T result = this.database.inTransaction(transaction -> {
			UnitOfWork work = new UnitOfWork(transaction);
			T value = action.apply(work);
			removed.addAll(work.removedFiles());
			afterCommit.addAll(work.afterCommitActions());
			return value;
		});
		this.releaseBlobs(removed);
		afterCommit.forEach(Runnable::run);
		return result;
	}
	
	@Nullable
	public FileEntity get(@NonNull String repository, @NonNull String path) throws SqlException {
		return get(this.database, repository, path);
	}
	
	@Nullable
	public FileEntity get(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path) throws SqlException {
		return get(work.sql(), repository, path);
	}
	
	@NonNull
	public List<FileEntity> list(@NonNull String repository, @NonNull String prefix) throws SqlException {
		return list(this.database, repository, prefix, 0, Long.MAX_VALUE);
	}
	
	/**
	 * Lists one page of the files below the prefix, ordered by path.<br>
	 */
	@NonNull
	public List<FileEntity> list(@NonNull String repository, @NonNull String prefix, long offset, long limit) throws SqlException {
		return list(this.database, repository, prefix, offset, limit);
	}
	
	public long count(@NonNull String repository, @NonNull String prefix) throws SqlException {
		return this.database.from(FILES).select().where(prefixCondition(repository, prefix)).count();
	}
	
	/**
	 * Lists the direct content of a directory, the subdirectories are computed by the database so a listing does not load the whole subtree.<br>
	 *
	 * @param prefix The path of the directory with a trailing slash, empty for the root
	 */
	@NonNull
	public DirectoryListing listDirectory(@NonNull String repository, @NonNull String prefix) throws SqlException {
		// The part of the path below the directory and the position of its first slash (0 for files directly in the directory)
		SqlExpression<String> rest = Sql.substring(FILE_PATH, prefix.codePointCount(0, prefix.length()) + 1, MAX_PATH_LENGTH);
		SqlExpression<Integer> slash = Sql.position(rest, Sql.of("/", SqlTypes.TEXT), SqlTypes.INTEGER);
		
		List<String> directories = this.database.from(FILES).select(Sql.left(rest, slash))
			.where(SqlCondition.allOf(prefixCondition(repository, prefix), Sql.greaterThan(slash, 0)))
			.distinct()
			.fetch();
		List<FileEntity> files = this.database.from(FILES).select()
			.where(SqlCondition.allOf(prefixCondition(repository, prefix), Sql.equalTo(slash, 0)))
			.orderBy(FILE_PATH.ascending())
			.fetch();
		return new DirectoryListing(new TreeSet<>(directories), files.stream().filter(file -> file.path().startsWith(prefix)).toList());
	}
	
	/**
	 * Lists the direct content of a directory with only the visible files, a subdirectory is listed if a visible file is below it.<br>
	 * All files below the directory are loaded, it serves callers that may only read a part of the repository.<br>
	 *
	 * @param prefix The path of the directory with a trailing slash, empty for the root
	 */
	@NonNull
	public DirectoryListing listDirectory(@NonNull String repository, @NonNull String prefix, @NonNull Predicate<FileEntity> visible) throws SqlException {
		SortedSet<String> directories = new TreeSet<>();
		List<FileEntity> files = new ArrayList<>();
		for (FileEntity file : this.list(repository, prefix)) {
			if (!file.path().startsWith(prefix) || !visible.test(file)) {
				continue;
			}
			int slash = file.path().indexOf('/', prefix.length());
			if (slash < 0) {
				files.add(file);
			} else {
				directories.add(file.path().substring(prefix.length(), slash + 1));
			}
		}
		return new DirectoryListing(directories, files);
	}
	
	/**
	 * Lists path, digest and creation time of the files below the prefix, ordered by path, without loading their metadata.<br>
	 */
	@NonNull
	public List<FileState> states(@NonNull String repository, @NonNull String prefix) throws SqlException {
		List<FileState> states = new ArrayList<>();
		for (var row : this.database.from(FILES).select(FILE_PATH, FILE_SHA256, FILE_CREATED_AT).where(prefixCondition(repository, prefix)).orderBy(FILE_PATH.ascending()).fetch()) {
			if (row.first().startsWith(prefix)) {
				states.add(new FileState(row.first(), row.second(), row.third()));
			}
		}
		return states;
	}
	
	@NonNull
	public List<FileEntity> listByPackage(@NonNull String repository, @NonNull String packageName) throws SqlException {
		return listByPackage(this.database, repository, packageName);
	}
	
	@NonNull
	public List<FileEntity> listByPackage(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName) throws SqlException {
		return listByPackage(work.sql(), repository, packageName);
	}
	
	@NonNull
	private static List<FileEntity> listByPackage(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName) throws SqlException {
		return sql.from(FILES).select()
			.where(SqlCondition.allOf(Sql.equalTo(FILE_REPOSITORY, repository), Sql.equalTo(FILE_PACKAGE, packageName)))
			.orderBy(FILE_CREATED_AT.ascending())
			.fetch();
	}
	
	@NonNull
	public List<FileEntity> listByVersion(@NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		return listByVersion(this.database, repository, packageName, version);
	}
	
	@NonNull
	public List<FileEntity> listByVersion(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		return listByVersion(work.sql(), repository, packageName, version);
	}
	
	@NonNull
	public StoredBlob upload(@NonNull InputStream input) throws IOException {
		return this.blobStore.store(input);
	}
	
	@NonNull
	public StoredBlob upload(byte @NonNull [] data) throws IOException {
		return this.blobStore.store(data);
	}
	
	/**
	 * Records a file in the repository, replacing an existing file at the same path.<br>
	 * A file at the path that was committed concurrently is not replaced, the insert fails with a unique violation instead.<br>
	 */
	@NonNull
	public FileEntity put(@NonNull String repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version, @Nullable String metadata, @Nullable String createdBy) throws SqlException {
		return this.transaction(work -> this.put(work, repository, path, blob, contentType, packageName, version, metadata, createdBy));
	}
	
	@NonNull
	public FileEntity put(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version, @Nullable String metadata, @Nullable String createdBy) throws SqlException {
		return this.put(work, repository, path, blob, contentType, packageName, version, metadata, createdBy, true, true);
	}
	
	/**
	 * Records a file at a path the caller found empty in the same transaction, without replacing anything.<br>
	 * A file committed at the path in between makes the insert fail with a unique violation, so the unique key decides
	 * a race of uploads to an immutable path instead of the later upload silently replacing the earlier one.<br>
	 */
	@NonNull
	public FileEntity insert(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version, @Nullable String metadata, @Nullable String createdBy) throws SqlException {
		return this.put(work, repository, path, blob, contentType, packageName, version, metadata, createdBy, true, false);
	}
	
	/**
	 * Records a file that belongs to a file published in the same transaction, such as the {@code go.mod} and the {@code .info} of a Go module zip,
	 * like {@link #insert} but without a publish event of its own, because the event of the published file already announces the version.<br>
	 */
	@NonNull
	public FileEntity insertCompanion(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @NonNull String packageName, @NonNull String version, @Nullable String createdBy) throws SqlException {
		return this.put(work, repository, path, blob, contentType, packageName, version, null, createdBy, false, false);
	}
	
	/**
	 * Records a cached copy of an artifact fetched from a remote repository, without firing a publish webhook.<br>
	 */
	@NonNull
	public FileEntity putCached(@NonNull String repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType) throws SqlException {
		return this.transaction(work -> this.putCached(work, repository, path, blob, contentType, null, null, null));
	}

	/**
	 * Records a cached copy of an artifact fetched from a remote repository inside a transaction, without firing a publish webhook.<br>
	 * The package and version make the cached artifact a file of the version, like a published one.<br>
	 */
	@NonNull
	public FileEntity putCached(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version, @Nullable String metadata) throws SqlException {
		return this.put(work, repository, path, blob, contentType, packageName, version, metadata, REMOTE_CACHE_CREATOR, false, true);
	}
	
	/**
	 * Records the content of a stored file under a path of another repository, for a promotion. The content is not copied, blobs are content addressed,
	 * and no publish event is fired, the promotion is announced as a whole.<br>
	 *
	 * @param replace Whether a file at the path is replaced, otherwise a file at the path makes the insert fail with a unique violation
	 */
	@NonNull
	public FileEntity copy(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version, @Nullable String metadata, @Nullable String createdBy, boolean replace) throws SqlException {
		return this.put(work, repository, path, blob, contentType, packageName, version, metadata, createdBy, false, replace);
	}
	
	/**
	 * The stored content of a file.<br>
	 */
	@NonNull
	public static StoredBlob blobOf(@NonNull FileEntity file) {
		return new StoredBlob(file.sha256(), file.sha1(), file.md5(), file.sha512(), file.size());
	}
	
	@NonNull
	private FileEntity put(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version, @Nullable String metadata, @Nullable String createdBy, boolean notify, boolean replace) throws SqlException {
		FileEntity file = new FileEntity(repository, path, packageName, version, blob.size(), blob.sha256(), blob.sha1(), blob.md5(), blob.sha512(), contentType, metadata, Instant.now(), createdBy);
		// Every format records its files here, so a deletion of the version that runs at the same time either sees this file or is committed before it
		if (packageName != null && version != null) {
			PackageService.lockForFile(work.sql(), repository, packageName, version);
		}
		FileEntity previous = replace ? get(work.sql(), repository, path) : null;
		// Checked in the transaction of the insert with the real size, the size a client declares may be missing or wrong
		this.requireQuota(work.sql(), repository, blob.size(), previous == null ? 0 : previous.size(), true);
		// Only the file read here is replaced: a file a concurrent upload committed after this read is not deleted,
		// the insert then fails with a unique violation instead of silently overwriting an immutable path
		if (previous != null) {
			work.sql().from(FILES).delete().where(fileCondition(repository, path)).execute();
		}
		work.sql().from(FILES).insert(file).execute();
		if (!this.stored.isEmpty()) {
			work.afterCommit(() -> this.stored.forEach(listener -> listener.accept(file)));
		}
		if (previous != null && !previous.sha256().equals(blob.sha256())) {
			work.removed(List.of(previous));
		}
		if (notify) {
			this.changed(work, WebhookService.ARTIFACT_PUBLISHED, AuditService.ARTIFACT_PUBLISH, repository, path, packageName, createdBy);
		}
		return file;
	}
	
	public boolean delete(@NonNull String repository, @NonNull String path) throws SqlException {
		return this.transaction(work -> this.delete(work, repository, path));
	}
	
	public boolean delete(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path) throws SqlException {
		FileEntity file = get(work.sql(), repository, path);
		if (file == null) {
			return false;
		}
		work.sql().from(FILES).delete().where(fileCondition(repository, path)).execute();
		work.removed(List.of(file));
		this.changed(work, WebhookService.ARTIFACT_DELETED, AuditService.ARTIFACT_DELETE, repository, path, file.packageName(), null);
		return true;
	}
	
	/**
	 * Deletes a cached copy of a remote repository that its upstream replaced, without firing a delete webhook, it was never published.<br>
	 */
	public boolean deleteCached(@NonNull String repository, @NonNull String path) throws SqlException {
		return this.transaction(work -> this.deleteCached(work, repository, path));
	}
	
	/**
	 * Deletes a cached copy of a remote repository inside a transaction, without firing a delete webhook, it was never published.<br>
	 */
	public boolean deleteCached(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String path) throws SqlException {
		FileEntity file = get(work.sql(), repository, path);
		if (file == null) {
			return false;
		}
		work.sql().from(FILES).delete().where(fileCondition(repository, path)).execute();
		work.removed(List.of(file));
		return true;
	}

	@NonNull
	public List<FileEntity> deletePrefix(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String prefix) throws SqlException {
		List<FileEntity> files = list(work.sql(), repository, prefix, 0, Long.MAX_VALUE);
		for (FileEntity file : files) {
			work.sql().from(FILES).delete().where(fileCondition(repository, file.path())).execute();
		}
		work.removed(files);
		if (!files.isEmpty()) {
			// A folder with the files of several packages belongs to none of them
			String packageName = files.getFirst().packageName();
			boolean shared = files.stream().allMatch(file -> Objects.equals(file.packageName(), packageName));
			this.changed(work, WebhookService.ARTIFACT_DELETED, AuditService.ARTIFACT_DELETE, repository, prefix, shared ? packageName : null, null);
		}
		return files;
	}
	
	public int deleteVersion(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		List<FileEntity> files = listByVersion(work.sql(), repository, packageName, version);
		work.sql().from(FILES).delete().where(versionCondition(repository, packageName, version)).execute();
		work.removed(files);
		if (!files.isEmpty()) {
			this.changed(work, WebhookService.ARTIFACT_DELETED, AuditService.ARTIFACT_DELETE, repository, packageName + "@" + version, packageName, null);
		}
		return files.size();
	}
	
	/**
	 * Deletes the blobs of the given files if no other file references them anymore.<br>
	 * Blobs stored within the orphan grace period are kept, they may belong to an upload that is not committed yet.<br>
	 */
	public void releaseBlobs(@NonNull Collection<FileEntity> files) throws SqlException {
		Set<String> digests = new HashSet<>();
		for (FileEntity file : files) {
			digests.add(file.sha256());
		}
		for (String digest : digests) {
			this.blobStore.deleteIfUnreferenced(digest, this::isReferenced);
		}
	}
	
	/**
	 * Deletes the blobs that no file references, e.g. rejected uploads or blobs skipped by {@link #releaseBlobs(Collection)}, in every storage location.<br>
	 * They are found in the database without listing a location, see {@link BlobStore#sweepOrphans}.<br>
	 *
	 * @return The number of deleted blobs and the locations that could not be reached
	 */
	public BlobStore.@NonNull SweepResult sweepOrphanedBlobs() throws SqlException {
		return this.blobStore.sweepOrphans(this::isReferenced);
	}
	
	/**
	 * Whether a file of any repository references the blob.<br>
	 */
	public boolean isReferenced(@NonNull String sha256) throws SqlException {
		return this.database.from(FILES).select().where(Sql.equalTo(FILE_SHA256, sha256)).exists();
	}
	
	public void serve(@NonNull Context ctx, @NonNull FileEntity file) throws IOException {
		this.serve(ctx, file, file.contentType());
	}
	
	/**
	 * Writes the file to the response and counts the download, supports HEAD and range requests.<br>
	 * A HEAD request, a revalidation answered with 304 and a range that does not start at the beginning of the file are not counted.<br>
	 */
	public void serve(@NonNull Context ctx, @NonNull FileEntity file, @NonNull String contentType) throws IOException {
		this.serve(ctx, file, contentType, true);
	}
	
	/**
	 * Writes a blob that is not recorded as a file of the repository, e.g. an upstream file of a remote repository that was not cached
	 * because it would exceed the storage quota. It is not counted as a download, statistics are kept for stored files only.<br>
	 */
	public void serveUncounted(@NonNull Context ctx, @NonNull FileEntity file) throws IOException {
		this.serve(ctx, file, file.contentType(), false);
	}
	
	/**
	 * Writes the file to the response like {@link #serve(Context, FileEntity, String)}.<br>
	 *
	 * @param count Whether the download counts, false for metadata a client fetches besides the artifact itself, such as the {@code go.mod} of a Go module
	 */
	public void serve(@NonNull Context ctx, @NonNull FileEntity file, @NonNull String contentType, boolean count) throws IOException {
		if (!this.blobStore.exists(file.sha256())) {
			throw HttpError.notFound("Content of " + file.path() + " is missing from storage");
		}
		// Every request answered from the cache of a remote repository keeps the cached copy from expiring, also a HEAD, a 304 and an uncounted file
		if (REMOTE_CACHE_CREATOR.equals(file.createdBy())) {
			this.downloads.recordAccess(file);
		}
		
		String etag = "\"" + file.sha256() + "\"";
		ctx.header("ETag", etag);
		ctx.header("Accept-Ranges", "bytes");
		// Serve stored artifacts as downloads, not inline, so an uploaded html/svg can not execute script in this origin
		ctx.header("X-Content-Type-Options", "nosniff");
		ctx.header("Content-Disposition", "attachment" + contentDispositionFilename(file.path()));
		ctx.header("X-Checksum-Sha1", file.sha1());
		ctx.header("X-Checksum-Sha256", file.sha256());
		ctx.header("X-Checksum-Md5", file.md5());
		ctx.header("Last-Modified", Requests.httpDate(file.createdAt()));
		
		if (etag.equals(ctx.header("If-None-Match"))) {
			ctx.status(304);
			return;
		}
		if (Requests.isHead(ctx)) {
			ctx.contentType(contentType);
			ctx.header("Content-Length", String.valueOf(file.size()));
			ctx.status(200);
			return;
		}
		long[] range = parseRange(ctx.header("Range"), file.size());
		if (range == UNSATISFIABLE) {
			ctx.status(416).contentType(contentType);
			ctx.header("Content-Range", "bytes */" + file.size());
			ctx.result("");
			return;
		}
		// A resumed or parallel download fetches several ranges, only the range at the start of the file counts as a download
		if (count && (range == null || range[0] == 0)) {
			this.downloads.record(file);
		}
		if (range != null) {
			long length = range[1] - range[0] + 1;
			InputStream input = this.blobStore.open(file.sha256(), range[0]);
			ctx.status(206).contentType(contentType);
			ctx.header("Content-Range", "bytes " + range[0] + "-" + range[1] + "/" + file.size());
			ctx.header("Content-Length", String.valueOf(length));
			ctx.result(new BoundedInputStream(input, length));
			return;
		}
		ctx.contentType(contentType);
		ctx.header("Content-Length", String.valueOf(file.size()));
		ctx.result(this.blobStore.open(file.sha256()));
	}
	
	/**
	 * The identity of a stored file, enough to detect that the files below a prefix changed.<br>
	 */
	public record FileState(@NonNull String path, @NonNull String sha256, @NonNull Instant createdAt) {}
	
	/**
	 * The direct content of a directory.<br>
	 *
	 * @param directories The names of the subdirectories with a trailing slash, sorted
	 * @param files The files directly in the directory, sorted by path
	 */
	public record DirectoryListing(@NonNull SortedSet<String> directories, @NonNull List<FileEntity> files) {
		
		public boolean isEmpty() {
			return this.directories.isEmpty() && this.files.isEmpty();
		}
	}
	
	private static final class BoundedInputStream extends java.io.FilterInputStream {
		
		private long remaining;
		
		private BoundedInputStream(@NonNull InputStream input, long limit) {
			super(input);
			this.remaining = limit;
		}
		
		@Override
		public int read() throws IOException {
			if (this.remaining <= 0) {
				return -1;
			}
			int value = super.read();
			if (value >= 0) {
				this.remaining--;
			}
			return value;
		}
		
		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			if (this.remaining <= 0) {
				return -1;
			}
			int read = super.read(buffer, offset, (int) Math.min(length, this.remaining));
			if (read > 0) {
				this.remaining -= read;
			}
			return read;
		}
	}
}
