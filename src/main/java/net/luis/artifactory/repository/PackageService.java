package net.luis.artifactory.repository;

import net.luis.artifactory.database.Conditions;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.DistTagEntity;
import net.luis.artifactory.database.entity.PackageVersionEntity;
import net.luis.utils.io.database.*;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static net.luis.artifactory.database.Tables.*;

/**
 * Stores package versions with their ecosystem specific metadata (json) and npm style dist tags.<br>
 * Methods taking a {@link UnitOfWork} run inside the transaction of the unit, all others run on their own.<br>
 */
public class PackageService {
	
	private final SqlDatabase database;
	private final List<Consumer<PackageVersionEntity>> created = new CopyOnWriteArrayList<>();
	private final List<Consumer<PackageVersionEntity>> deleted = new CopyOnWriteArrayList<>();
	
	public PackageService(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}
	
	/**
	 * Calls the listener with every new version once the transaction that created it was committed, e.g. to scan it for vulnerabilities.<br>
	 */
	public void onCreated(@NonNull Consumer<PackageVersionEntity> listener) {
		this.created.add(Objects.requireNonNull(listener, "Listener must not be null"));
	}
	
	/**
	 * Calls the listener with every deleted version once the transaction that deleted it was committed, only the key of the version is set.<br>
	 */
	public void onDeleted(@NonNull Consumer<PackageVersionEntity> listener) {
		this.deleted.add(Objects.requireNonNull(listener, "Listener must not be null"));
	}
	
	private void notify(@NonNull UnitOfWork work, @NonNull List<Consumer<PackageVersionEntity>> listeners, @NonNull PackageVersionEntity entity) {
		if (!listeners.isEmpty()) {
			work.afterCommit(() -> listeners.forEach(listener -> listener.accept(entity)));
		}
	}
	
	@Nullable
	private static PackageVersionEntity get(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		return sql.from(PACKAGE_VERSIONS).select().where(versionCondition(repository, packageName, version)).fetchOneOrNull();
	}
	
	@NonNull
	private static List<PackageVersionEntity> versions(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName) throws SqlException {
		return sql.from(PACKAGE_VERSIONS).select()
			.where(SqlCondition.allOf(Sql.equalTo(VERSION_REPOSITORY, repository), Sql.equalTo(VERSION_PACKAGE, packageName)))
			.orderBy(VERSION_CREATED_AT.ascending())
			.fetch();
	}
	
	private static void updateMetadata(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName, @NonNull String version, @NonNull String metadata) throws SqlException {
		sql.from(PACKAGE_VERSIONS).update().set(VERSION_METADATA, metadata).where(versionCondition(repository, packageName, version)).execute();
	}
	
	@NonNull
	private static SqlCondition versionCondition(@NonNull String repository, @NonNull String packageName, @NonNull String version) {
		return SqlCondition.allOf(Sql.equalTo(VERSION_REPOSITORY, repository), Sql.equalTo(VERSION_PACKAGE, packageName), Sql.equalTo(VERSION_VERSION, version));
	}
	
	@NonNull
	private static SqlCondition nameCondition(@NonNull String repository, @NonNull String query) {
		if (query.isEmpty()) {
			return Sql.equalTo(VERSION_REPOSITORY, repository);
		}
		return SqlCondition.allOf(Sql.equalTo(VERSION_REPOSITORY, repository), Conditions.containsIgnoreCase(VERSION_PACKAGE, query));
	}
	
	@NonNull
	private static Map<String, String> tags(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName) throws SqlException {
		Map<String, String> tags = new LinkedHashMap<>();
		List<DistTagEntity> entities = sql.from(DIST_TAGS).select()
			.where(SqlCondition.allOf(Sql.equalTo(TAG_REPOSITORY, repository), Sql.equalTo(TAG_PACKAGE, packageName)))
			.orderBy(TAG_NAME.ascending())
			.fetch();
		for (DistTagEntity entity : entities) {
			tags.put(entity.tag(), entity.version());
		}
		return tags;
	}
	
	/**
	 * Points the tag to the version, safe against a concurrent creation of the same tag.<br>
	 * The row of the version is locked for share first, so a tag is never set on a version that a concurrent transaction deletes:
	 * a deletion that locked the version for update first makes this wait and the tag is not set, a deletion that comes later sees the tag.<br>
	 *
	 * @return false if the version does not exist (any more) and the tag was not set
	 */
	private static boolean setTag(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName, @NonNull String tag, @NonNull String version) throws SqlException {
		if (sql.from(PACKAGE_VERSIONS).select().where(versionCondition(repository, packageName, version)).forShare().fetchOneOrNull() == null) {
			return false;
		}
		SqlCondition condition = tagCondition(repository, packageName, tag);
		if (sql.from(DIST_TAGS).update().set(TAG_VERSION, version).where(condition).execute() > 0) {
			return true;
		}
		if (sql.from(DIST_TAGS).insert(new DistTagEntity(repository, packageName, tag, version), TAG_REPOSITORY, TAG_PACKAGE, TAG_NAME).execute() == 0) {
			sql.from(DIST_TAGS).update().set(TAG_VERSION, version).where(condition).execute();
		}
		return true;
	}
	
	private static boolean deleteTag(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName, @NonNull String tag) throws SqlException {
		return sql.from(DIST_TAGS).delete().where(tagCondition(repository, packageName, tag)).execute() > 0;
	}
	
	@NonNull
	private static SqlCondition tagCondition(@NonNull String repository, @NonNull String packageName, @NonNull String tag) {
		return SqlCondition.allOf(Sql.equalTo(TAG_REPOSITORY, repository), Sql.equalTo(TAG_PACKAGE, packageName), Sql.equalTo(TAG_NAME, tag));
	}
	
	/**
	 * Locks the version a file is recorded for, in the transaction that records the file, before the file is inserted.<br>
	 * A deletion of the version (the retention jobs, a delete by hand) locks it for update and deletes it only once none of its files is left.
	 * Without this lock an upload that was not committed yet when the deletion read the files would leave its file without a version.
	 * With it either the upload commits first and the deletion sees its file, or the upload waits until the deletion is committed,
	 * finds no version and records the file together with a new version.
	 * The lock is exclusive and not for share, because the upload may update the version afterwards (e.g. its metadata),
	 * and two uploads holding a shared lock that both want to update the version would deadlock.<br>
	 *
	 * @return The version, null if it does not exist (any more)
	 */
	@Nullable
	static PackageVersionEntity lockForFile(@NonNull SqlProvider sql, @NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		return sql.from(PACKAGE_VERSIONS).select().where(versionCondition(repository, packageName, version)).forUpdate().fetchOneOrNull();
	}
	
	@Nullable
	public PackageVersionEntity get(@NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		return get(this.database, repository, packageName, version);
	}
	
	@Nullable
	public PackageVersionEntity get(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		return get(work.sql(), repository, packageName, version);
	}
	
	@NonNull
	public List<PackageVersionEntity> versions(@NonNull String repository, @NonNull String packageName) throws SqlException {
		return versions(this.database, repository, packageName);
	}
	
	@NonNull
	public List<PackageVersionEntity> versions(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName) throws SqlException {
		return versions(work.sql(), repository, packageName);
	}
	
	/**
	 * Returns the versions of all packages of a repository whose metadata contains the text, with one query.<br>
	 * The text is matched literally anywhere in the metadata, the caller checks where it occurs.<br>
	 */
	@NonNull
	public List<PackageVersionEntity> versionsWithMetadataContaining(@NonNull String repository, @NonNull String text) throws SqlException {
		return this.database.from(PACKAGE_VERSIONS).select()
			.where(SqlCondition.allOf(Sql.equalTo(VERSION_REPOSITORY, repository), Conditions.contains(VERSION_METADATA, text)))
			.fetch();
	}
	
	/**
	 * Returns the versions of several packages with one query, keyed by package name and each ordered by creation time.<br>
	 * Packages without versions are missing from the result.<br>
	 */
	@NonNull
	public Map<String, List<PackageVersionEntity>> versions(@NonNull String repository, @NonNull Collection<String> packageNames) throws SqlException {
		Map<String, List<PackageVersionEntity>> result = new HashMap<>();
		if (packageNames.isEmpty()) {
			return result;
		}
		List<PackageVersionEntity> versions = this.database.from(PACKAGE_VERSIONS).select()
			.where(SqlCondition.allOf(Sql.equalTo(VERSION_REPOSITORY, repository), Sql.in(VERSION_PACKAGE, packageNames.toArray(String[]::new))))
			.orderBy(VERSION_CREATED_AT.ascending())
			.fetch();
		for (PackageVersionEntity version : versions) {
			result.computeIfAbsent(version.packageName(), _ -> new ArrayList<>()).add(version);
		}
		return result;
	}
	
	/**
	 * Returns the dist tags of several packages with one query, keyed by package name.<br>
	 * Packages without tags are missing from the result.<br>
	 */
	@NonNull
	public Map<String, Map<String, String>> tags(@NonNull String repository, @NonNull Collection<String> packageNames) throws SqlException {
		Map<String, Map<String, String>> result = new HashMap<>();
		if (packageNames.isEmpty()) {
			return result;
		}
		List<DistTagEntity> entities = this.database.from(DIST_TAGS).select()
			.where(SqlCondition.allOf(Sql.equalTo(TAG_REPOSITORY, repository), Sql.in(TAG_PACKAGE, packageNames.toArray(String[]::new))))
			.orderBy(TAG_NAME.ascending())
			.fetch();
		for (DistTagEntity entity : entities) {
			result.computeIfAbsent(entity.packageName(), _ -> new LinkedHashMap<>()).put(entity.tag(), entity.version());
		}
		return result;
	}
	
	/**
	 * Returns all versions of all packages of a repository, ordered by package name and creation time.<br>
	 */
	@NonNull
	public List<PackageVersionEntity> allVersions(@NonNull String repository) throws SqlException {
		return this.database.from(PACKAGE_VERSIONS).select().where(Sql.equalTo(VERSION_REPOSITORY, repository)).orderBy(VERSION_PACKAGE.ascending(), VERSION_CREATED_AT.ascending()).fetch();
	}
	
	@NonNull
	public List<String> packageNames(@NonNull String repository) throws SqlException {
		return this.packageNames(repository, "", 0, Long.MAX_VALUE);
	}
	
	/**
	 * Returns one page of the package names containing the query (case-insensitive), sorted by name.<br>
	 */
	@NonNull
	public List<String> packageNames(@NonNull String repository, @NonNull String query, long offset, long limit) throws SqlException {
		var select = this.database.from(PACKAGE_VERSIONS).select(VERSION_PACKAGE).where(nameCondition(repository, query)).distinct().orderBy(VERSION_PACKAGE.ascending());
		if (offset > 0) {
			select = select.offset(offset);
		}
		if (limit < Long.MAX_VALUE) {
			select = select.limit(limit);
		}
		return select.fetch();
	}
	
	public long countPackages(@NonNull String repository, @NonNull String query) throws SqlException {
		return this.database.from(PACKAGE_VERSIONS).select(Sql.count(VERSION_PACKAGE, true)).where(nameCondition(repository, query)).fetchOne();
	}
	
	@NonNull
	public PackageVersionEntity create(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version, @NonNull String metadata, @Nullable String createdBy) throws SqlException {
		PackageVersionEntity entity = new PackageVersionEntity(repository, packageName, version, metadata, false, Instant.now(), createdBy);
		work.sql().from(PACKAGE_VERSIONS).insert(entity).execute();
		this.notify(work, this.created, entity);
		return entity;
	}
	
	/**
	 * Creates the version if it does not exist yet, a concurrent creation of the same version is not an error.<br>
	 *
	 * @return true if the version was created
	 */
	public boolean ensure(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version, @NonNull String metadata, @Nullable String createdBy) throws SqlException {
		PackageVersionEntity entity = new PackageVersionEntity(repository, packageName, version, metadata, false, Instant.now(), createdBy);
		boolean inserted = work.sql().from(PACKAGE_VERSIONS).insert(entity, VERSION_REPOSITORY, VERSION_PACKAGE, VERSION_VERSION).execute() > 0;
		if (inserted) {
			this.notify(work, this.created, entity);
		}
		return inserted;
	}
	
	/**
	 * Creates the version if it does not exist yet, otherwise replaces its metadata.<br>
	 */
	public void upsert(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version, @NonNull String metadata, @Nullable String createdBy) throws SqlException {
		if (!this.ensure(work, repository, packageName, version, metadata, createdBy)) {
			this.updateMetadata(work, repository, packageName, version, metadata);
		}
	}
	
	public void updateMetadata(@NonNull String repository, @NonNull String packageName, @NonNull String version, @NonNull String metadata) throws SqlException {
		updateMetadata(this.database, repository, packageName, version, metadata);
	}
	
	public void updateMetadata(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version, @NonNull String metadata) throws SqlException {
		updateMetadata(work.sql(), repository, packageName, version, metadata);
	}
	
	public boolean setYanked(@NonNull String repository, @NonNull String packageName, @NonNull String version, boolean yanked) throws SqlException {
		return this.database.from(PACKAGE_VERSIONS).update().set(VERSION_YANKED, yanked).where(versionCondition(repository, packageName, version)).execute() > 0;
	}
	
	public boolean setYanked(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version, boolean yanked) throws SqlException {
		return work.sql().from(PACKAGE_VERSIONS).update().set(VERSION_YANKED, yanked).where(versionCondition(repository, packageName, version)).execute() > 0;
	}
	
	/**
	 * Updates the metadata and the yanked flag of a version in one statement.<br>
	 */
	public boolean setYanked(@NonNull String repository, @NonNull String packageName, @NonNull String version, boolean yanked, @NonNull String metadata) throws SqlException {
		return this.database.from(PACKAGE_VERSIONS).update()
			.set(VERSION_YANKED, yanked)
			.set(VERSION_METADATA, metadata)
			.where(versionCondition(repository, packageName, version))
			.execute() > 0;
	}
	
	public boolean delete(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		boolean removed = work.sql().from(PACKAGE_VERSIONS).delete().where(versionCondition(repository, packageName, version)).execute() > 0;
		if (removed) {
			this.notify(work, this.deleted, new PackageVersionEntity(repository, packageName, version, "{}", false, Instant.now(), null));
		}
		return removed;
	}
	
	@NonNull
	public Map<String, String> tags(@NonNull String repository, @NonNull String packageName) throws SqlException {
		return tags(this.database, repository, packageName);
	}
	
	@NonNull
	public Map<String, String> tags(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName) throws SqlException {
		return tags(work.sql(), repository, packageName);
	}
	
	/**
	 * Points the tag to the version in a transaction of its own, the lock of the version is held until the tag is written.<br>
	 *
	 * @return false if the version does not exist (any more) and the tag was not set
	 */
	public boolean setTag(@NonNull String repository, @NonNull String packageName, @NonNull String tag, @NonNull String version) throws SqlException {
		return this.database.inTransaction(transaction -> setTag(transaction, repository, packageName, tag, version));
	}
	
	/**
	 * @return false if the version does not exist (any more) and the tag was not set
	 */
	public boolean setTag(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String tag, @NonNull String version) throws SqlException {
		return setTag(work.sql(), repository, packageName, tag, version);
	}
	
	/**
	 * Locks the versions of a package for update and returns them ordered by creation time, inside the transaction of a deletion.<br>
	 * A tag can not be set on a locked version until the transaction ends, see {@link #setTag(UnitOfWork, String, String, String, String)},
	 * and an upload that updates a version waits as well.<br>
	 */
	@NonNull
	public List<PackageVersionEntity> lockVersions(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName) throws SqlException {
		return work.sql().from(PACKAGE_VERSIONS).select()
			.where(SqlCondition.allOf(Sql.equalTo(VERSION_REPOSITORY, repository), Sql.equalTo(VERSION_PACKAGE, packageName)))
			.orderBy(VERSION_CREATED_AT.ascending())
			.forUpdate()
			.fetch();
	}
	
	/**
	 * Locks a version for update inside the transaction of a deletion, see {@link #lockVersions(UnitOfWork, String, String)}.<br>
	 *
	 * @return The version, null if it does not exist
	 */
	@Nullable
	public PackageVersionEntity lockVersion(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String version) throws SqlException {
		return work.sql().from(PACKAGE_VERSIONS).select().where(versionCondition(repository, packageName, version)).forUpdate().fetchOneOrNull();
	}
	
	/**
	 * Creates a tag that points to the version, or locks the existing tag until the transaction ends and returns the version it points to.<br>
	 * A concurrent transaction that creates or claims the same tag waits for this one, so a check of the current version of a tag
	 * and the move of the tag can not be overtaken by a concurrent move.<br>
	 *
	 * @return The version the tag pointed to, null if the tag was created by this call
	 */
	@Nullable
	public String claimTag(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String tag, @NonNull String version) throws SqlException {
		SqlProvider sql = work.sql();
		if (sql.from(DIST_TAGS).insert(new DistTagEntity(repository, packageName, tag, version), TAG_REPOSITORY, TAG_PACKAGE, TAG_NAME).execute() > 0) {
			return null;
		}
		DistTagEntity current = sql.from(DIST_TAGS).select().where(tagCondition(repository, packageName, tag)).forUpdate().fetchOneOrNull();
		if (current == null) {
			// Deleted after the insert found it, the tag is free again
			setTag(sql, repository, packageName, tag, version);
			return null;
		}
		return current.version();
	}
	
	public boolean deleteTag(@NonNull String repository, @NonNull String packageName, @NonNull String tag) throws SqlException {
		return deleteTag(this.database, repository, packageName, tag);
	}
	
	public boolean deleteTag(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName, @NonNull String tag) throws SqlException {
		return deleteTag(work.sql(), repository, packageName, tag);
	}
	
	public void deleteTags(@NonNull UnitOfWork work, @NonNull String repository, @NonNull String packageName) throws SqlException {
		work.sql().from(DIST_TAGS).delete().where(SqlCondition.allOf(Sql.equalTo(TAG_REPOSITORY, repository), Sql.equalTo(TAG_PACKAGE, packageName))).execute();
	}
}
