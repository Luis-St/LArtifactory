package net.luis.artifactory.repository;

import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.PackageDocumentEntity;
import net.luis.artifactory.storage.BlobStore;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.SqlProvider;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.*;
import java.util.function.Supplier;

import static net.luis.artifactory.database.Tables.*;

/**
 * Keeps the README and the LICENSE of package versions, they are extracted from the files of a version on its first view and stored as text.<br>
 * <p>
 *     The documents are extracted lazily instead of at upload time, so the versions that existed before, the cached versions of remote repositories
 *     and promoted versions get them the same way without a job that reads every artifact of an instance.
 *     A version whose files changed (a redeploy, a version published again after a delete) has another fingerprint and is extracted again.
 * </p>
 */
public class DocumentService {

	private final SqlDatabase database;

	public DocumentService(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}

	/**
	 * The hash of the paths and digests of the files, it changes whenever a file of the version is added, replaced or removed.<br>
	 */
	@NonNull
	public static String fingerprint(@NonNull List<FileEntity> files) {
		StringBuilder state = new StringBuilder();
		files.stream().sorted(Comparator.comparing(FileEntity::path)).forEach(file -> state.append(file.path()).append('\0').append(file.sha256()).append('\n'));
		return BlobStore.sha256Hex(state.toString());
	}

	@NonNull
	private static SqlCondition condition(@NonNull String repository, @NonNull String packageName, @NonNull String version) {
		return SqlCondition.allOf(Sql.equalTo(DOCUMENT_REPOSITORY, repository), Sql.equalTo(DOCUMENT_PACKAGE, packageName), Sql.equalTo(DOCUMENT_VERSION, version));
	}

	@Nullable
	private static Document readme(@NonNull PackageDocumentEntity entity) {
		return entity.readme() == null ? null : new Document(Objects.requireNonNullElse(entity.readmeName(), "README"), Objects.requireNonNullElse(entity.readmeFormat(), "text"), entity.readme(), entity.readmeTruncated());
	}

	@Nullable
	private static Document license(@NonNull PackageDocumentEntity entity) {
		return entity.license() == null ? null : new Document(Objects.requireNonNullElse(entity.licenseName(), "LICENSE"), Objects.requireNonNullElse(entity.licenseFormat(), "text"), entity.license(), entity.licenseTruncated());
	}

	/**
	 * Returns the documents of a version, the stored ones if its files did not change since they were extracted, otherwise extracted again and stored.<br>
	 *
	 * @param files The files of the version
	 * @param extract Extracts the documents from the files
	 */
	@NonNull
	public Documents documents(@NonNull String repository, @NonNull String packageName, @NonNull String version, @NonNull List<FileEntity> files, @NonNull Supplier<Documents> extract) throws SqlException {
		String fingerprint = fingerprint(files);
		PackageDocumentEntity stored = this.database.from(PACKAGE_DOCUMENTS).select().where(condition(repository, packageName, version)).fetchOneOrNull();
		if (stored != null && stored.fingerprint().equals(fingerprint)) {
			return new Documents(readme(stored), license(stored));
		}
		Documents documents = extract.get();
		Document readme = documents.readme();
		Document license = documents.license();
		PackageDocumentEntity entity = new PackageDocumentEntity(repository, packageName, version, fingerprint,
			readme == null ? null : readme.name(), readme == null ? null : readme.format(), readme == null ? null : readme.content(), readme != null && readme.truncated(),
			license == null ? null : license.name(), license == null ? null : license.format(), license == null ? null : license.content(), license != null && license.truncated(), Instant.now());
		try {
			this.database.inTransaction(transaction -> {
				transaction.from(PACKAGE_DOCUMENTS).delete().where(condition(repository, packageName, version)).execute();
				return transaction.from(PACKAGE_DOCUMENTS).insert(entity).execute();
			});
		} catch (SqlException e) {
			// A concurrent view of the same version stored them first, they are the same documents
			if (!SqlErrors.isUniqueViolation(e)) {
				throw e;
			}
		}
		return documents;
	}

	/**
	 * Deletes the documents of versions that were deleted, run by the maintenance job.<br>
	 * A version published again with the same files would get the same documents, the others are extracted again because of their fingerprint.<br>
	 *
	 * @return The number of deleted rows
	 */
	public int prune() throws SqlException {
		var orphans = this.database.from(PACKAGE_DOCUMENTS).select(DOCUMENT_REPOSITORY, DOCUMENT_PACKAGE, DOCUMENT_VERSION)
			.leftJoin(PACKAGE_VERSIONS, SqlCondition.allOf(Sql.equalTo(VERSION_REPOSITORY, DOCUMENT_REPOSITORY), Sql.equalTo(VERSION_PACKAGE, DOCUMENT_PACKAGE), Sql.equalTo(VERSION_VERSION, DOCUMENT_VERSION)))
			.where(Sql.isNull(VERSION_VERSION)).fetch();
		int deleted = 0;
		for (var row : orphans) {
			deleted += this.database.from(PACKAGE_DOCUMENTS).delete().where(condition(row.first(), row.second(), row.third())).execute();
		}
		return deleted;
	}

	/**
	 * Deletes the documents of a repository, in the transaction that deletes the repository.<br>
	 */
	public void delete(@NonNull SqlProvider sql, @NonNull String repository) throws SqlException {
		sql.from(PACKAGE_DOCUMENTS).delete().where(Sql.equalTo(DOCUMENT_REPOSITORY, repository)).execute();
	}

	/**
	 * A README or LICENSE of a package.<br>
	 *
	 * @param name The file name it was read from
	 * @param format {@code markdown} or {@code text}
	 * @param content The text, cut off after the maximum size
	 * @param truncated Whether the file was longer and was cut off
	 */
	public record Document(@NonNull String name, @NonNull String format, @NonNull String content, boolean truncated) {}

	/**
	 * The documents of a package version, each null if the version has none.<br>
	 */
	public record Documents(@Nullable Document readme, @Nullable Document license) {

		public static final Documents NONE = new Documents(null, null);
	}
}
