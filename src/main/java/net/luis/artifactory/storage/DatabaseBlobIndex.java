package net.luis.artifactory.storage;

import net.luis.artifactory.database.entity.BlobDeletionEntity;
import net.luis.artifactory.database.entity.BlobEntity;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static net.luis.artifactory.database.Tables.*;

/**
 * The {@link BlobIndex} in the tables {@code blobs} and {@code blob_deletions}.<br>
 */
public class DatabaseBlobIndex implements BlobIndex {
	
	private final SqlDatabase database;
	
	public DatabaseBlobIndex(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}
	
	@NonNull
	private static IOException failed(@NonNull String action, @NonNull SqlException e) {
		return new IOException("Failed to " + action + " in the blob index", e);
	}
	
	@NonNull
	private static SqlCondition deletionCondition(@NonNull String sha256, @NonNull String location) {
		return SqlCondition.allOf(Sql.equalTo(BLOB_DELETION_SHA256, sha256), Sql.equalTo(BLOB_DELETION_LOCATION, location));
	}
	
	@Override
	public @Nullable BlobEntity find(@NonNull String sha256) throws IOException {
		try {
			return this.database.from(BLOBS).select().where(Sql.equalTo(BLOB_SHA256, sha256)).fetchOneOrNull();
		} catch (SqlException e) {
			throw failed("find a blob", e);
		}
	}
	
	@Override
	public void put(@NonNull BlobEntity blob) throws IOException {
		try {
			this.database.from(BLOBS).upsert(blob, BLOB_SHA256).execute();
		} catch (SqlException e) {
			throw failed("record a blob", e);
		}
	}
	
	@Override
	public void touch(@NonNull String sha256, @NonNull Instant storedAt) throws IOException {
		try {
			this.database.from(BLOBS).update().set(BLOB_STORED_AT, storedAt).where(Sql.equalTo(BLOB_SHA256, sha256)).execute();
		} catch (SqlException e) {
			throw failed("refresh a blob", e);
		}
	}
	
	@Override
	public boolean move(@NonNull String sha256, @NonNull String from, @NonNull String to) throws IOException {
		try {
			return this.database.from(BLOBS).update().set(BLOB_LOCATION, to).where(SqlCondition.allOf(Sql.equalTo(BLOB_SHA256, sha256), Sql.equalTo(BLOB_LOCATION, from))).execute() > 0;
		} catch (SqlException e) {
			throw failed("move a blob", e);
		}
	}
	
	@Override
	public void remove(@NonNull String sha256) throws IOException {
		try {
			this.database.from(BLOBS).delete().where(Sql.equalTo(BLOB_SHA256, sha256)).execute();
		} catch (SqlException e) {
			throw failed("remove a blob", e);
		}
	}
	
	@Override
	public @NonNull List<BlobEntity> list(@NonNull String location, @Nullable String after, int limit) throws IOException {
		try {
			SqlCondition condition = after == null ? Sql.equalTo(BLOB_LOCATION, location) : SqlCondition.allOf(Sql.equalTo(BLOB_LOCATION, location), Sql.greaterThan(BLOB_SHA256, after));
			return this.database.from(BLOBS).select().where(condition).orderBy(BLOB_SHA256.ascending()).limit(limit).fetch();
		} catch (SqlException e) {
			throw failed("list blobs", e);
		}
	}
	
	@Override
	public @NonNull List<String> unreferenced(@NonNull String location, @NonNull Instant storedBefore, @Nullable String after, int limit) throws IOException {
		try {
			List<SqlCondition> conditions = new ArrayList<>(List.of(Sql.equalTo(BLOB_LOCATION, location), Sql.lessThan(BLOB_STORED_AT, storedBefore), Sql.isNull(FILE_SHA256)));
			if (after != null) {
				conditions.add(Sql.greaterThan(BLOB_SHA256, after));
			}
			// An anti join, it walks the index of the blobs of the location and looks every digest up in the index of the files
			return this.database.from(BLOBS).select(BLOB_SHA256)
				.leftJoin(FILES, Sql.equalTo(FILE_SHA256, BLOB_SHA256))
				.where(SqlCondition.allOf(conditions))
				.orderBy(BLOB_SHA256.ascending())
				.limit(limit)
				.fetch();
		} catch (SqlException e) {
			throw failed("list unreferenced blobs", e);
		}
	}
	
	@Override
	public void scheduleDeletion(@NonNull String sha256, @NonNull String location, @NonNull Instant dueAt) throws IOException {
		try {
			this.database.from(BLOB_DELETIONS).upsert(new BlobDeletionEntity(sha256, location, dueAt), List.of(BLOB_DELETION_SHA256, BLOB_DELETION_LOCATION)).execute();
		} catch (SqlException e) {
			throw failed("schedule a deletion", e);
		}
	}
	
	@Override
	public boolean deletionPending(@NonNull String sha256, @NonNull String location) throws IOException {
		try {
			return this.database.from(BLOB_DELETIONS).select().where(deletionCondition(sha256, location)).exists();
		} catch (SqlException e) {
			throw failed("check a deletion", e);
		}
	}
	
	@Override
	public @NonNull List<BlobDeletionEntity> dueDeletions(@NonNull Instant now, int limit) throws IOException {
		try {
			return this.database.from(BLOB_DELETIONS).select().where(Sql.lessThan(BLOB_DELETION_DUE_AT, now)).orderBy(BLOB_DELETION_DUE_AT.ascending()).limit(limit).fetch();
		} catch (SqlException e) {
			throw failed("list due deletions", e);
		}
	}
	
	@Override
	public void removeDeletion(@NonNull String sha256, @NonNull String location) throws IOException {
		try {
			this.database.from(BLOB_DELETIONS).delete().where(deletionCondition(sha256, location)).execute();
		} catch (SqlException e) {
			throw failed("remove a deletion", e);
		}
	}
}
