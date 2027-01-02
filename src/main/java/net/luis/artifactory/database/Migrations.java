package net.luis.artifactory.database;

import net.luis.artifactory.database.entity.*;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.table.SqlColumn;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import net.luis.utils.io.database.index.SqlIndexMethod;
import net.luis.utils.io.database.migration.*;
import net.luis.utils.io.database.table.SqlTable;
import net.luis.utils.io.database.type.SqlTypes;
import net.luis.utils.io.database.type.parameter.SqlParameter;
import net.luis.utils.util.Version;
import org.jspecify.annotations.NonNull;

import java.time.Instant;
import java.util.*;

import static net.luis.artifactory.database.Tables.*;

/**
 * Schema changes applied on top of the {@link Tables#BASELINE baseline} tables, in version order.<br>
 * Applied migrations are recorded in the database, a migration must never be changed once it was released, add a new one instead.<br>
 */
public final class Migrations {
	
	/**
	 * The id and name of the storage location the schema migration creates for the blobs stored before storage locations existed.<br>
	 */
	public static final String DEFAULT_LOCATION = "default";
	private static final int MIGRATION_BATCH_SIZE = 500;
	public static final List<SqlMigration> ALL = List.of(
		migration(Version.of(1, 1, 0), "Indexes for blob references, package lookups and tokens", (builder, _) -> {
			builder.createIndex(FILES, "idx_files_sha256", index -> index.columns(FILE_SHA256).method(SqlIndexMethod.BTREE));
			builder.createIndex(FILES, "idx_files_package_version", index -> index.columns(FILE_REPOSITORY, FILE_PACKAGE, FILE_VERSION).method(SqlIndexMethod.BTREE));
			builder.createIndex(TOKENS, "idx_tokens_username", index -> index.columns(TOKEN_USERNAME).method(SqlIndexMethod.BTREE));
			builder.createIndex(PERMISSIONS, "idx_permissions_username", index -> index.columns(PERMISSION_USERNAME).method(SqlIndexMethod.BTREE));
		}, (builder, _) -> {
			builder.dropIndex(PERMISSIONS, "idx_permissions_username");
			builder.dropIndex(TOKENS, "idx_tokens_username");
			builder.dropIndex(FILES, "idx_files_package_version");
			builder.dropIndex(FILES, "idx_files_sha256");
		}),
		migration(Version.of(1, 2, 0), "Web ui sessions", (builder, _) -> {
			builder.createTable(SESSIONS, table -> table
				.column(SESSION_ID, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(SESSION_USERNAME, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(SESSION_HASH, SqlTypes.STRING.configure(SqlParameter.length(64)), column -> column.notNull().unique())
				.column(SESSION_CREATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(SESSION_EXPIRES_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(SESSION_ID)
			);
			builder.createIndex(SESSIONS, "idx_sessions_username", index -> index.columns(SESSION_USERNAME).method(SqlIndexMethod.BTREE));
		}, (builder, _) -> builder.dropTable(SESSIONS)),
		migration(Version.of(1, 3, 0), "Token metadata, audit log, webhooks, remote and virtual repositories", (builder, _) -> {
			builder.createTable(TOKEN_META, table -> table
				.column(TOKEN_META_ID, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(TOKEN_META_ALLOWED_IPS, SqlTypes.TEXT)
				.column(TOKEN_META_RATE_LIMIT, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(TOKEN_META_LAST_USED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)))
				.column(TOKEN_META_LAST_USED_IP, SqlTypes.STRING.configure(SqlParameter.length(64)))
				.primaryKey(TOKEN_META_ID)
			);
			builder.createTable(AUDIT_LOG, table -> table
				.column(AUDIT_ID, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(AUDIT_TIMESTAMP, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(AUDIT_ACTOR, SqlTypes.STRING.configure(SqlParameter.length(128)))
				.column(AUDIT_ACTION, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(AUDIT_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)))
				.column(AUDIT_TARGET, SqlTypes.STRING.configure(SqlParameter.length(1024)))
				.column(AUDIT_IP, SqlTypes.STRING.configure(SqlParameter.length(64)))
				.column(AUDIT_DETAIL, SqlTypes.TEXT)
				.primaryKey(AUDIT_ID)
			);
			builder.createIndex(AUDIT_LOG, "idx_audit_log_timestamp", index -> index.columns(AUDIT_TIMESTAMP).method(SqlIndexMethod.BTREE));
			builder.createTable(WEBHOOKS, table -> table
				.column(WEBHOOK_ID, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(WEBHOOK_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)))
				.column(WEBHOOK_URL, SqlTypes.STRING.configure(SqlParameter.length(1024)), SqlMigrationColumnBuilder::notNull)
				.column(WEBHOOK_SECRET, SqlTypes.STRING.configure(SqlParameter.length(256)))
				.column(WEBHOOK_EVENTS, SqlTypes.TEXT)
				.column(WEBHOOK_ACTIVE, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(WEBHOOK_CREATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(WEBHOOK_CREATED_BY, SqlTypes.STRING.configure(SqlParameter.length(128)))
				.primaryKey(WEBHOOK_ID)
			);
			builder.createTable(WEBHOOK_DELIVERIES, table -> table
				.column(DELIVERY_ID, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(DELIVERY_WEBHOOK, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(DELIVERY_EVENT, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(DELIVERY_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)))
				.column(DELIVERY_SUCCESS, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(DELIVERY_STATUS, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(DELIVERY_ERROR, SqlTypes.TEXT)
				.column(DELIVERY_CREATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(DELIVERY_ID)
			);
			builder.createIndex(WEBHOOK_DELIVERIES, "idx_webhook_deliveries_webhook", index -> index.columns(DELIVERY_WEBHOOK).method(SqlIndexMethod.BTREE));
			builder.createTable(REMOTE_REPOSITORIES, table -> table
				.column(REMOTE_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(REMOTE_URL, SqlTypes.STRING.configure(SqlParameter.length(1024)), SqlMigrationColumnBuilder::notNull)
				.column(REMOTE_CACHE_ENABLED, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(REMOTE_USERNAME, SqlTypes.STRING.configure(SqlParameter.length(256)))
				.column(REMOTE_PASSWORD, SqlTypes.STRING.configure(SqlParameter.length(512)))
				.primaryKey(REMOTE_REPOSITORY)
			);
			builder.createTable(VIRTUAL_MEMBERS, table -> table
				.column(VIRTUAL_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(VIRTUAL_MEMBER, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(VIRTUAL_POSITION, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.primaryKey(VIRTUAL_REPOSITORY, VIRTUAL_MEMBER)
			);
		}, (builder, _) -> {
			builder.dropTable(VIRTUAL_MEMBERS);
			builder.dropTable(REMOTE_REPOSITORIES);
			builder.dropTable(WEBHOOK_DELIVERIES);
			builder.dropTable(WEBHOOKS);
			builder.dropTable(AUDIT_LOG);
			builder.dropTable(TOKEN_META);
		}),
		migration(Version.of(1, 4, 0), "Stored repository classes, restricted sessions and audit indexes", (builder, _) -> {
			// Existing repositories get their class from their remote configuration or members on startup, see RepositoryService#backfillKinds
			builder.createTable(REPOSITORY_KINDS, table -> table
				.column(KIND_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(KIND_KIND, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(KIND_REPOSITORY)
			);
			builder.addColumn(SESSION_LEVEL, SqlTypes.STRING.configure(SqlParameter.length(16)));
			builder.addColumn(SESSION_TOKEN_ID, SqlTypes.STRING.configure(SqlParameter.length(36)));
			builder.createIndex(SESSIONS, "idx_sessions_token", index -> index.columns(SESSION_TOKEN_ID).method(SqlIndexMethod.BTREE));
			builder.createIndex(AUDIT_LOG, "idx_audit_log_actor", index -> index.columns(AUDIT_ACTOR).method(SqlIndexMethod.BTREE));
			builder.createIndex(AUDIT_LOG, "idx_audit_log_repository", index -> index.columns(AUDIT_REPOSITORY).method(SqlIndexMethod.BTREE));
		}, (builder, _) -> {
			builder.dropIndex(AUDIT_LOG, "idx_audit_log_repository");
			builder.dropIndex(AUDIT_LOG, "idx_audit_log_actor");
			builder.dropIndex(SESSIONS, "idx_sessions_token");
			builder.dropColumn(SESSION_TOKEN_ID);
			builder.dropColumn(SESSION_LEVEL);
			builder.dropTable(REPOSITORY_KINDS);
		}),
		migration(Version.of(1, 5, 0), "Email addresses and two-factor authentication", (builder, _) -> {
			// A separate table instead of new user columns, the baseline creates the users table with all of its current columns
			builder.createTable(USER_SECURITY, table -> table
				.column(SECURITY_USERNAME, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(SECURITY_EMAIL, SqlTypes.STRING.configure(SqlParameter.length(320)), column -> column.unique())
				.column(SECURITY_TOTP_SECRET, SqlTypes.STRING.configure(SqlParameter.length(256)))
				.column(SECURITY_TOTP_ENABLED, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(SECURITY_EMAIL_MFA_ENABLED, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(SECURITY_TOTP_LAST_STEP, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(SECURITY_RECOVERY_CODES, SqlTypes.TEXT)
				.primaryKey(SECURITY_USERNAME)
			);
		}, (builder, _) -> builder.dropTable(USER_SECURITY)),
		migration(Version.of(2, 1, 0), "Instance and repository settings, job runs and download statistics", (builder, _) -> {
			builder.createTable(INSTANCE_SETTINGS, table -> table
				.column(SETTING_KEY, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(SETTING_VALUE, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(SETTING_UPDATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(SETTING_UPDATED_BY, SqlTypes.STRING.configure(SqlParameter.length(128)))
				.primaryKey(SETTING_KEY)
			);
			builder.createTable(REPOSITORY_SETTINGS, table -> table
				.column(REPOSITORY_SETTING_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(REPOSITORY_SETTING_KEY, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(REPOSITORY_SETTING_VALUE, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(REPOSITORY_SETTING_UPDATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(REPOSITORY_SETTING_UPDATED_BY, SqlTypes.STRING.configure(SqlParameter.length(128)))
				.primaryKey(REPOSITORY_SETTING_REPOSITORY, REPOSITORY_SETTING_KEY)
			);
			builder.createTable(JOB_RUNS, table -> table
				.column(JOB_RUN_JOB, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(JOB_RUN_STARTED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(JOB_RUN_FINISHED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(JOB_RUN_SUCCESS, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(JOB_RUN_SUMMARY, SqlTypes.TEXT)
				.column(JOB_RUN_ERROR, SqlTypes.TEXT)
				.column(JOB_RUN_TRIGGER, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(JOB_RUN_JOB)
			);
			// A separate table instead of columns of files, a file row is replaced on a redeploy and the baseline creates files with all of its current columns
			builder.createTable(DOWNLOAD_STATS, table -> table
				.column(DOWNLOAD_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(DOWNLOAD_PATH, SqlTypes.STRING.configure(SqlParameter.length(1024)), SqlMigrationColumnBuilder::notNull)
				.column(DOWNLOAD_COUNT, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(DOWNLOAD_LAST_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(DOWNLOAD_REPOSITORY, DOWNLOAD_PATH)
			);
		}, (builder, _) -> {
			builder.dropTable(DOWNLOAD_STATS);
			builder.dropTable(JOB_RUNS);
			builder.dropTable(REPOSITORY_SETTINGS);
			builder.dropTable(INSTANCE_SETTINGS);
		}),
		migration(Version.of(2, 2, 0), "Groups and access grants for users and groups, optionally restricted to a pattern", (builder, _) -> {
			builder.createTable(GROUPS, table -> table
				.column(GROUP_NAME, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(GROUP_DESCRIPTION, SqlTypes.TEXT)
				.column(GROUP_CREATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(GROUP_NAME)
			);
			builder.createTable(GROUP_MEMBERS, table -> table
				.column(MEMBER_GROUP, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(MEMBER_USERNAME, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(MEMBER_GROUP, MEMBER_USERNAME)
			);
			builder.createIndex(GROUP_MEMBERS, "idx_group_members_username", index -> index.columns(MEMBER_USERNAME).method(SqlIndexMethod.BTREE));
			// A new table instead of new columns of permissions, its primary key has to include the subject type and the pattern
			builder.createTable(GRANTS, table -> table
				.column(GRANT_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(GRANT_SUBJECT_TYPE, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(GRANT_SUBJECT, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(GRANT_PATTERN, SqlTypes.STRING.configure(SqlParameter.length(256)), SqlMigrationColumnBuilder::notNull)
				.column(GRANT_LEVEL, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(GRANT_REPOSITORY, GRANT_SUBJECT_TYPE, GRANT_SUBJECT, GRANT_PATTERN)
			);
			builder.createIndex(GRANTS, "idx_access_grants_subject", index -> index.columns(GRANT_SUBJECT_TYPE, GRANT_SUBJECT).method(SqlIndexMethod.BTREE));
		}, (builder, _) -> {
			builder.dropTable(GRANTS);
			builder.dropTable(GROUP_MEMBERS);
			builder.dropTable(GROUPS);
		}),
		// A data step runs while its migration is collected, before the tables of the same migration exist, so the permissions are moved by a migration of their own
		migration(Version.of(2, 2, 1), "Existing permissions become grants of their user on the whole repository", (builder, _) -> {
			List<PermissionEntity> permissions = new ArrayList<>();
			builder.data(PERMISSIONS, query -> permissions.addAll(query.select().fetch()));
			builder.data(GRANTS, query -> {
				for (PermissionEntity permission : permissions) {
					query.insert(new GrantEntity(permission.repository(), GrantEntity.USER, permission.username(), "", permission.level())).execute();
				}
			});
			builder.data(PERMISSIONS, query -> query.delete().allowAll().execute());
		}, (builder, _) -> {
			// Grants of groups and grants restricted to a pattern have no equivalent in the old table and are dropped with the table
			List<GrantEntity> grants = new ArrayList<>();
			builder.data(GRANTS, query -> grants.addAll(query.select().where(SqlCondition.allOf(Sql.equalTo(GRANT_SUBJECT_TYPE, GrantEntity.USER), Sql.equalTo(GRANT_PATTERN, ""))).fetch()));
			builder.data(PERMISSIONS, query -> {
				for (GrantEntity grant : grants) {
					query.insert(new PermissionEntity(grant.repository(), grant.subject(), grant.level())).execute();
				}
			});
			builder.data(GRANTS, query -> query.delete().allowAll().execute());
		}),
		migration(Version.of(2, 3, 0), "Cached metadata documents of remote repositories", (builder, _) -> {
			builder.createTable(REMOTE_METADATA, table -> table
				.column(METADATA_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(METADATA_KEY, SqlTypes.STRING.configure(SqlParameter.length(1024)), SqlMigrationColumnBuilder::notNull)
				.column(METADATA_CONTENT, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(METADATA_CONTENT_TYPE, SqlTypes.STRING.configure(SqlParameter.length(256)))
				.column(METADATA_URL, SqlTypes.STRING.configure(SqlParameter.length(2048)), SqlMigrationColumnBuilder::notNull)
				.column(METADATA_ETAG, SqlTypes.STRING.configure(SqlParameter.length(512)))
				.column(METADATA_LAST_MODIFIED, SqlTypes.STRING.configure(SqlParameter.length(128)))
				.column(METADATA_FETCHED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(METADATA_REPOSITORY, METADATA_KEY)
			);
		}, (builder, _) -> builder.dropTable(REMOTE_METADATA)),
		migration(Version.of(2, 4, 0), "Upstream signing keys of remote Debian repositories", (builder, _) -> {
			builder.addColumn(REMOTE_UPSTREAM_KEY, SqlTypes.TEXT);
		}, (builder, _) -> builder.dropColumn(REMOTE_UPSTREAM_KEY)),
		migration(Version.of(2, 5, 0), "README and LICENSE documents extracted from package versions", (builder, _) -> {
			// A table of its own instead of columns of package versions, the documents are a cache that is filled on the first view of a version
			builder.createTable(PACKAGE_DOCUMENTS, table -> table
				.column(DOCUMENT_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(DOCUMENT_PACKAGE, SqlTypes.STRING.configure(SqlParameter.length(256)), SqlMigrationColumnBuilder::notNull)
				.column(DOCUMENT_VERSION, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(DOCUMENT_FINGERPRINT, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(DOCUMENT_README_NAME, SqlTypes.STRING.configure(SqlParameter.length(256)))
				.column(DOCUMENT_README_FORMAT, SqlTypes.STRING.configure(SqlParameter.length(16)))
				.column(DOCUMENT_README, SqlTypes.TEXT)
				.column(DOCUMENT_README_TRUNCATED, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(DOCUMENT_LICENSE_NAME, SqlTypes.STRING.configure(SqlParameter.length(256)))
				.column(DOCUMENT_LICENSE_FORMAT, SqlTypes.STRING.configure(SqlParameter.length(16)))
				.column(DOCUMENT_LICENSE, SqlTypes.TEXT)
				.column(DOCUMENT_LICENSE_TRUNCATED, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(DOCUMENT_EXTRACTED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(DOCUMENT_REPOSITORY, DOCUMENT_PACKAGE, DOCUMENT_VERSION)
			);
		}, (builder, _) -> builder.dropTable(PACKAGE_DOCUMENTS)),
		migration(Version.of(2, 6, 0), "Tag patterns of OCI repositories whose tags can be moved without allowing redeploys", (builder, schema) -> {
			// The baseline creates the repositories with all of their current columns, only a database created before has to add it
			if (!schema.hasColumn(REPOSITORIES.name(), REPOSITORY_MUTABLE_TAGS.name())) {
				builder.addColumn(REPOSITORY_MUTABLE_TAGS, SqlTypes.TEXT);
			}
		}, (builder, _) -> builder.dropColumn(REPOSITORY_MUTABLE_TAGS)),
		migration(Version.of(2, 7, 0), "Storage locations, the location of every blob, delayed deletions of blob copies and storage migrations", (builder, _) -> {
			builder.createTable(STORAGE_LOCATIONS, table -> table
				.column(LOCATION_ID, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(LOCATION_NAME, SqlTypes.STRING.configure(SqlParameter.length(64)), column -> column.notNull().unique())
				.column(LOCATION_TYPE, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(LOCATION_CONFIG, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(LOCATION_STATE, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(LOCATION_WRITE_TARGET, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(LOCATION_CREATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(LOCATION_CREATED_BY, SqlTypes.STRING.configure(SqlParameter.length(128)))
				.column(LOCATION_MARKER, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(LOCATION_ID)
			);
			// A table of its own instead of a column of files, the same content is shared by many files and the location of a blob changes when it is migrated
			builder.createTable(BLOBS, table -> table
				.column(BLOB_SHA256, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(BLOB_LOCATION, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(BLOB_SIZE, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(BLOB_STORED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(BLOB_SHA256)
			);
			builder.createIndex(BLOBS, "idx_blobs_location", index -> index.columns(BLOB_LOCATION, BLOB_SHA256).method(SqlIndexMethod.BTREE));
			builder.createTable(BLOB_DELETIONS, table -> table
				.column(BLOB_DELETION_SHA256, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(BLOB_DELETION_LOCATION, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(BLOB_DELETION_DUE_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(BLOB_DELETION_SHA256, BLOB_DELETION_LOCATION)
			);
			builder.createTable(STORAGE_MIGRATIONS, table -> table
				.column(MIGRATION_ID, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_SOURCE, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_TARGET, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_STATE, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_SOURCE_STATE, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_TOTAL_BLOBS, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_TOTAL_BYTES, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_MOVED_BLOBS, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_MOVED_BYTES, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_FAILED_BLOBS, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_LAST_ERROR, SqlTypes.TEXT)
				.column(MIGRATION_VERIFY, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_CREATED_BY, SqlTypes.STRING.configure(SqlParameter.length(128)))
				.column(MIGRATION_CREATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(MIGRATION_STARTED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)))
				.column(MIGRATION_FINISHED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)))
				.primaryKey(MIGRATION_ID)
			);
		}, (builder, _) -> {
			builder.dropTable(STORAGE_MIGRATIONS);
			builder.dropTable(BLOB_DELETIONS);
			builder.dropTable(BLOBS);
			builder.dropTable(STORAGE_LOCATIONS);
		}),
		// A data step runs while its migration is collected, before the tables of the same migration exist, so the rows are added by a migration of their own
		migration(Version.of(2, 7, 1), "The default storage location holds every existing blob", (builder, _) -> {
			Instant now = Instant.now();
			// Without a path the location follows ARTIFACTORY_STORAGE_PATH, which is where the blobs were stored before, so no file has to move
			builder.data(STORAGE_LOCATIONS, query -> query.insert(new StorageLocationEntity(DEFAULT_LOCATION, DEFAULT_LOCATION, "local", "{}", "active", true, now, null, UUID.randomUUID().toString())).execute());
			List<BlobEntity> blobs = new ArrayList<>();
			builder.data(FILES, query -> {
				for (var row : query.select(FILE_SHA256, Sql.max(FILE_SIZE)).groupBy(FILE_SHA256).fetch()) {
					blobs.add(new BlobEntity(row.first(), DEFAULT_LOCATION, row.second(), now));
				}
			});
			builder.data(BLOBS, query -> {
				for (int start = 0; start < blobs.size(); start += MIGRATION_BATCH_SIZE) {
					query.insertOrIgnore(blobs.subList(start, Math.min(blobs.size(), start + MIGRATION_BATCH_SIZE)), List.of(BLOB_SHA256)).execute();
				}
			});
		}, (builder, _) -> {
			builder.data(BLOBS, query -> query.delete().allowAll().execute());
			builder.data(STORAGE_LOCATIONS, query -> query.delete().allowAll().execute());
		}),
		// 2.7.0 and 2.7.1 changed before their release, a database of a development build gets the final columns of the storage tables here
		migration(Version.of(2, 7, 2), "Marker ids of storage locations, source copies of migrated blobs are always deleted", (builder, schema) -> {
			if (schema.hasColumn(STORAGE_MIGRATIONS.name(), "delete_source")) {
				builder.dropColumn(schema.column(STORAGE_MIGRATIONS.name(), "delete_source"));
			}
			if (!schema.hasColumn(STORAGE_LOCATIONS.name(), LOCATION_MARKER.name())) {
				builder.addColumn(LOCATION_MARKER, SqlTypes.STRING.configure(SqlParameter.length(36)));
			}
		}, (_, _) -> {}),
		migration(Version.of(2, 8, 0), "Last accesses of the cached files of remote repositories for the expiry of the cache", (builder, _) -> {
			// A separate table instead of a column of the download statistics, an access is no download and must not change the counts
			builder.createTable(CACHE_ACCESSES, table -> table
				.column(ACCESS_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(ACCESS_PATH, SqlTypes.STRING.configure(SqlParameter.length(1024)), SqlMigrationColumnBuilder::notNull)
				.column(ACCESS_LAST_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(ACCESS_REPOSITORY, ACCESS_PATH)
			);
		}, (builder, _) -> builder.dropTable(CACHE_ACCESSES)),
		migration(Version.of(2, 9, 0), "Progress of the full sweeps of storage locations", (builder, _) -> {
			// A table of its own instead of columns of the locations, the progress changes after every prefix while the locations are kept in memory
			builder.createTable(STORAGE_SWEEPS, table -> table
				.column(SWEEP_LOCATION, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(SWEEP_NEXT_PREFIX, SqlTypes.STRING.configure(SqlParameter.length(2)))
				.column(SWEEP_REQUESTED, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(SWEEP_STARTED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)))
				.column(SWEEP_FINISHED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)))
				.column(SWEEP_DELETED_BLOBS, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(SWEEP_MISSING_BLOBS, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(SWEEP_DELETED_PARTS, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.primaryKey(SWEEP_LOCATION)
			);
		}, (builder, _) -> builder.dropTable(STORAGE_SWEEPS)),
		migration(Version.of(2, 10, 0), "Trusted keys, generated signatures and signature checks of repositories", (builder, _) -> {
			builder.createTable(TRUSTED_KEYS, table -> table
				.column(TRUSTED_KEY_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(TRUSTED_KEY_FINGERPRINT, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(TRUSTED_KEY_KIND, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(TRUSTED_KEY_KEY, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(TRUSTED_KEY_USER_IDS, SqlTypes.TEXT)
				.column(TRUSTED_KEY_EXPIRES_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)))
				.column(TRUSTED_KEY_ADDED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(TRUSTED_KEY_ADDED_BY, SqlTypes.STRING.configure(SqlParameter.length(128)))
				.primaryKey(TRUSTED_KEY_REPOSITORY, TRUSTED_KEY_FINGERPRINT)
			);
			// Tables of their own instead of files of the repository, the signatures are generated content and the checks are a cache
			builder.createTable(GENERATED_SIGNATURES, table -> table
				.column(GENERATED_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(GENERATED_PATH, SqlTypes.STRING.configure(SqlParameter.length(1024)), SqlMigrationColumnBuilder::notNull)
				.column(GENERATED_SHA256, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(GENERATED_FINGERPRINT, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(GENERATED_SIGNATURE, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(GENERATED_CREATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(GENERATED_REPOSITORY, GENERATED_PATH)
			);
			builder.createTable(SIGNATURE_CHECKS, table -> table
				.column(CHECK_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(CHECK_PATH, SqlTypes.STRING.configure(SqlParameter.length(1024)), SqlMigrationColumnBuilder::notNull)
				.column(CHECK_STATE, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(CHECK_STATUS, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(CHECK_RESULT, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(CHECK_CHECKED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(CHECK_REPOSITORY, CHECK_PATH)
			);
		}, (builder, _) -> {
			builder.dropTable(SIGNATURE_CHECKS);
			builder.dropTable(GENERATED_SIGNATURES);
			builder.dropTable(TRUSTED_KEYS);
		}),
		migration(Version.of(2, 11, 0), "Integrity checks of blobs, integrity problems of files and vulnerabilities of package versions", (builder, _) -> {
			builder.createTable(BLOB_CHECKS, table -> table
				.column(BLOB_CHECK_SHA256, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(BLOB_CHECK_STATUS, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(BLOB_CHECK_SIZE, SqlTypes.LONG)
				.column(BLOB_CHECK_ACTUAL_SHA256, SqlTypes.STRING.configure(SqlParameter.length(64)))
				.column(BLOB_CHECK_CHECKED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(BLOB_CHECK_SHA256)
			);
			builder.createTable(INTEGRITY_PROBLEMS, table -> table
				.column(PROBLEM_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(PROBLEM_PATH, SqlTypes.STRING.configure(SqlParameter.length(1024)), SqlMigrationColumnBuilder::notNull)
				.column(PROBLEM_SHA256, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(PROBLEM_KIND, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(PROBLEM_EXPECTED_SIZE, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(PROBLEM_ACTUAL_SIZE, SqlTypes.LONG)
				.column(PROBLEM_ACTUAL_SHA256, SqlTypes.STRING.configure(SqlParameter.length(64)))
				.column(PROBLEM_DETECTED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(PROBLEM_CHECKED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(PROBLEM_REPOSITORY, PROBLEM_PATH)
			);
			builder.createTable(OSV_VULNERABILITIES, table -> table
				.column(OSV_ID, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(OSV_MODIFIED, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(OSV_DATA, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(OSV_FETCHED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(OSV_ID)
			);
			builder.createTable(VULNERABILITY_SCANS, table -> table
				.column(SCAN_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(SCAN_PACKAGE, SqlTypes.STRING.configure(SqlParameter.length(256)), SqlMigrationColumnBuilder::notNull)
				.column(SCAN_VERSION, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(SCAN_ECOSYSTEM, SqlTypes.STRING.configure(SqlParameter.length(64)))
				.column(SCAN_SCANNED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(SCAN_REPOSITORY, SCAN_PACKAGE, SCAN_VERSION)
			);
			builder.createTable(VULNERABILITY_FINDINGS, table -> table
				.column(FINDING_REPOSITORY, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(FINDING_PACKAGE, SqlTypes.STRING.configure(SqlParameter.length(256)), SqlMigrationColumnBuilder::notNull)
				.column(FINDING_VERSION, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(FINDING_ID, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(FINDING_ALIASES, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(FINDING_SUMMARY, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(FINDING_SEVERITY, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(FINDING_RANK, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(FINDING_SCORE, SqlTypes.DOUBLE)
				.column(FINDING_VECTOR, SqlTypes.STRING.configure(SqlParameter.length(256)))
				.column(FINDING_AFFECTED, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(FINDING_FIXED, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(FINDING_REFERENCES, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(FINDING_FIRST_SEEN_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(FINDING_LAST_SEEN_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.column(FINDING_RESOLVED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)))
				.primaryKey(FINDING_REPOSITORY, FINDING_PACKAGE, FINDING_VERSION, FINDING_ID)
			);
			// The next blobs to verify are the least recently verified ones, and the overview lists the open findings by severity
			builder.createIndex(BLOB_CHECKS, "idx_blob_checks_checked_at", index -> index.columns(BLOB_CHECK_CHECKED_AT).method(SqlIndexMethod.BTREE));
			builder.createIndex(VULNERABILITY_FINDINGS, "idx_vulnerability_findings_rank", index -> index.columns(FINDING_RANK).method(SqlIndexMethod.BTREE));
		}, (builder, _) -> {
			builder.dropIndex(VULNERABILITY_FINDINGS, "idx_vulnerability_findings_rank");
			builder.dropIndex(BLOB_CHECKS, "idx_blob_checks_checked_at");
			builder.dropTable(VULNERABILITY_FINDINGS);
			builder.dropTable(VULNERABILITY_SCANS);
			builder.dropTable(OSV_VULNERABILITIES);
			builder.dropTable(INTEGRITY_PROBLEMS);
			builder.dropTable(BLOB_CHECKS);
		}),
		migration(Version.of(2, 12, 0), "Room for the encrypted upstream passwords and webhook secrets", (builder, _) -> {
			// The credentials are stored encrypted, which makes them longer than the plain values the columns were sized for
			builder.alterColumn(REMOTE_PASSWORD, alter -> alter.setType(SqlTypes.TEXT));
			builder.alterColumn(WEBHOOK_SECRET, alter -> alter.setType(SqlTypes.TEXT));
		}, (builder, _) -> {
			builder.alterColumn(REMOTE_PASSWORD, alter -> alter.setType(SqlTypes.STRING.configure(SqlParameter.length(512))));
			builder.alterColumn(WEBHOOK_SECRET, alter -> alter.setType(SqlTypes.STRING.configure(SqlParameter.length(256))));
		}),
		migration(Version.of(2, 13, 0), "Packages found in blobs and the package of a version a vulnerability was found in", (builder, _) -> {
			builder.createTable(BLOB_CATALOGS, table -> table
				.column(CATALOG_SHA256, SqlTypes.STRING.configure(SqlParameter.length(64)), SqlMigrationColumnBuilder::notNull)
				.column(CATALOG_KIND, SqlTypes.STRING.configure(SqlParameter.length(16)), SqlMigrationColumnBuilder::notNull)
				.column(CATALOG_REVISION, SqlTypes.LONG, SqlMigrationColumnBuilder::notNull)
				.column(CATALOG_DATA, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(CATALOG_ANALYZED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(CATALOG_SHA256, CATALOG_KIND)
			);
			builder.addColumn(FINDING_COMPONENT, SqlTypes.TEXT);
		}, (builder, _) -> {
			builder.dropColumn(FINDING_COMPONENT);
			builder.dropTable(BLOB_CATALOGS);
		}),
		migration(Version.of(2, 14, 0), "Custom payloads of webhooks", (builder, _) -> builder.addColumn(WEBHOOK_PAYLOADS, SqlTypes.TEXT), (builder, _) -> builder.dropColumn(WEBHOOK_PAYLOADS)),
		migration(Version.of(2, 15, 0), "Paths of webhooks per event", (builder, _) -> builder.addColumn(WEBHOOK_PATHS, SqlTypes.TEXT), (builder, _) -> builder.dropColumn(WEBHOOK_PATHS)),
		migration(Version.of(2, 16, 0), "Mail notifications of users", (builder, _) -> builder.createTable(MAIL_NOTIFICATIONS, table -> table
			.column(NOTIFICATION_USERNAME, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
			.column(NOTIFICATION_EVENTS, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
			.column(NOTIFICATION_REPOSITORIES, SqlTypes.TEXT)
			.column(NOTIFICATION_OWN_CHANGES, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
			.primaryKey(NOTIFICATION_USERNAME)
		), (builder, _) -> builder.dropTable(MAIL_NOTIFICATIONS)),
		migration(Version.of(2, 17, 0), "Several mail notifications per user with conditions", (builder, _) -> {
			// The single choice per user was never part of a release, there is nothing to convert
			builder.dropTable(MAIL_NOTIFICATIONS);
			builder.createTable(MAIL_NOTIFICATIONS, table -> table
				.column(NOTIFICATION_ID, SqlTypes.STRING.configure(SqlParameter.length(36)), SqlMigrationColumnBuilder::notNull)
				.column(NOTIFICATION_USERNAME, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(NOTIFICATION_NAME, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(NOTIFICATION_ACTIVE, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(NOTIFICATION_EVENTS, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(NOTIFICATION_REPOSITORIES, SqlTypes.TEXT)
				.column(NOTIFICATION_OWN_CHANGES, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.column(NOTIFICATION_CREATED_AT, SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SqlMigrationColumnBuilder::notNull)
				.primaryKey(NOTIFICATION_ID)
			);
		}, (builder, _) -> {
			builder.dropTable(MAIL_NOTIFICATIONS);
			builder.createTable(MAIL_NOTIFICATIONS, table -> table
				.column(NOTIFICATION_USERNAME, SqlTypes.STRING.configure(SqlParameter.length(128)), SqlMigrationColumnBuilder::notNull)
				.column(NOTIFICATION_EVENTS, SqlTypes.TEXT, SqlMigrationColumnBuilder::notNull)
				.column(NOTIFICATION_REPOSITORIES, SqlTypes.TEXT)
				.column(NOTIFICATION_OWN_CHANGES, SqlTypes.BOOLEAN, SqlMigrationColumnBuilder::notNull)
				.primaryKey(NOTIFICATION_USERNAME)
			);
		}),
		migration(Version.of(2, 18, 0), "Description and repository types of mail notifications", (builder, _) -> {
			builder.addColumn(NOTIFICATION_DESCRIPTION, SqlTypes.TEXT);
			builder.addColumn(NOTIFICATION_REPOSITORY_TYPES, SqlTypes.TEXT);
		}, (builder, _) -> {
			builder.dropColumn(NOTIFICATION_REPOSITORY_TYPES);
			builder.dropColumn(NOTIFICATION_DESCRIPTION);
		}),
		migration(Version.of(3, 0, 0), "Ids of repositories and room for their references", (builder, schema) -> {
			// The baseline creates the repositories with all of their current columns, only a database created before has to add it
			if (!schema.hasColumn(REPOSITORIES.name(), REPOSITORY_ID.name())) {
				builder.addColumn(REPOSITORY_ID, SqlTypes.STRING.configure(SqlParameter.length(36)));
			}
			builder.alterColumn(AUDIT_REPOSITORY, alter -> alter.setType(SqlTypes.STRING.configure(SqlParameter.length(96))));
			builder.alterColumn(DELIVERY_REPOSITORY, alter -> alter.setType(SqlTypes.STRING.configure(SqlParameter.length(96))));
		}, (_, _) -> {
			throw irreversible();
		}),
		migration(Version.of(3, 0, 1), "Everything that belongs to a repository refers to its id instead of its name", (builder, _) -> assignRepositoryIds(builder), (_, _) -> {
			throw irreversible();
		}),
		migration(Version.of(3, 0, 2), "Repositories of different types can have the same name", (builder, _) -> {
			// The name was the primary key, in a new database it is already the id and is only created again
			builder.dropConstraint(REPOSITORIES, "repositories_pkey");
			builder.alterColumn(REPOSITORY_ID, alter -> alter.setNullable(false));
			builder.addCompositePrimaryKey(REPOSITORIES, "repositories_pkey", REPOSITORY_ID);
			builder.addUniqueConstraint(REPOSITORIES, "uq_repositories_type_name", REPOSITORY_TYPE, REPOSITORY_NAME);
		}, (_, _) -> {
			throw irreversible();
		})
	);
	
	private Migrations() {}
	
	@NonNull
	private static UnsupportedOperationException irreversible() {
		return new UnsupportedOperationException("Repositories can have the same name since this version, restore a backup to go back");
	}
	
	/**
	 * Gives every repository an id and replaces its name with the id in the rows that belong to it.<br>
	 * The audit log and the webhook deliveries outlive the repository, they get its readable reference instead.<br>
	 */
	private static void assignRepositoryIds(@NonNull SqlMigrationBuilder builder) throws SqlException {
		Map<String, String> ids = new LinkedHashMap<>();
		Map<String, String> references = new LinkedHashMap<>();
		builder.data(REPOSITORIES, query -> {
			for (var row : query.select(REPOSITORY_NAME, REPOSITORY_TYPE).where(Sql.isNull(REPOSITORY_ID)).fetch()) {
				ids.put(row.first(), UUID.randomUUID().toString());
				references.put(row.first(), RepositoryEntity.reference(row.second(), row.first()));
			}
		});
		replace(builder, REPOSITORIES, REPOSITORY_NAME, REPOSITORY_ID, ids);
		replace(builder, REPOSITORY_KINDS, KIND_REPOSITORY, KIND_REPOSITORY, ids);
		replace(builder, PERMISSIONS, PERMISSION_REPOSITORY, PERMISSION_REPOSITORY, ids);
		replace(builder, FILES, FILE_REPOSITORY, FILE_REPOSITORY, ids);
		replace(builder, PACKAGE_VERSIONS, VERSION_REPOSITORY, VERSION_REPOSITORY, ids);
		replace(builder, DIST_TAGS, TAG_REPOSITORY, TAG_REPOSITORY, ids);
		replace(builder, REMOTE_REPOSITORIES, REMOTE_REPOSITORY, REMOTE_REPOSITORY, ids);
		replace(builder, REMOTE_METADATA, METADATA_REPOSITORY, METADATA_REPOSITORY, ids);
		replace(builder, VIRTUAL_MEMBERS, VIRTUAL_REPOSITORY, VIRTUAL_REPOSITORY, ids);
		replace(builder, VIRTUAL_MEMBERS, VIRTUAL_MEMBER, VIRTUAL_MEMBER, ids);
		replace(builder, WEBHOOKS, WEBHOOK_REPOSITORY, WEBHOOK_REPOSITORY, ids);
		replace(builder, REPOSITORY_SETTINGS, REPOSITORY_SETTING_REPOSITORY, REPOSITORY_SETTING_REPOSITORY, ids);
		replace(builder, DOWNLOAD_STATS, DOWNLOAD_REPOSITORY, DOWNLOAD_REPOSITORY, ids);
		replace(builder, CACHE_ACCESSES, ACCESS_REPOSITORY, ACCESS_REPOSITORY, ids);
		replace(builder, GRANTS, GRANT_REPOSITORY, GRANT_REPOSITORY, ids);
		replace(builder, PACKAGE_DOCUMENTS, DOCUMENT_REPOSITORY, DOCUMENT_REPOSITORY, ids);
		replace(builder, TRUSTED_KEYS, TRUSTED_KEY_REPOSITORY, TRUSTED_KEY_REPOSITORY, ids);
		replace(builder, GENERATED_SIGNATURES, GENERATED_REPOSITORY, GENERATED_REPOSITORY, ids);
		replace(builder, SIGNATURE_CHECKS, CHECK_REPOSITORY, CHECK_REPOSITORY, ids);
		replace(builder, INTEGRITY_PROBLEMS, PROBLEM_REPOSITORY, PROBLEM_REPOSITORY, ids);
		replace(builder, VULNERABILITY_SCANS, SCAN_REPOSITORY, SCAN_REPOSITORY, ids);
		replace(builder, VULNERABILITY_FINDINGS, FINDING_REPOSITORY, FINDING_REPOSITORY, ids);
		replace(builder, AUDIT_LOG, AUDIT_REPOSITORY, AUDIT_REPOSITORY, references);
		replace(builder, WEBHOOK_DELIVERIES, DELIVERY_REPOSITORY, DELIVERY_REPOSITORY, references);
		builder.data(MAIL_NOTIFICATIONS, query -> {
			for (var row : query.select(NOTIFICATION_ID, NOTIFICATION_REPOSITORIES).where(Sql.isNull(NOTIFICATION_REPOSITORIES).not()).fetch()) {
				String repositories = String.join(",", Arrays.stream(row.second().split(",")).map(name -> ids.getOrDefault(name, name)).toList());
				query.update().set(NOTIFICATION_REPOSITORIES, repositories).where(Sql.equalTo(NOTIFICATION_ID, row.first())).execute();
			}
		});
	}
	
	/**
	 * Sets the column of the rows of every repository, found by its name in the other column, to the value of the repository.<br>
	 */
	private static <E> void replace(@NonNull SqlMigrationBuilder builder, @NonNull SqlTable<E> table, @NonNull SqlColumn<E, String> name, @NonNull SqlColumn<E, String> column,
									@NonNull Map<String, String> values) throws SqlException {
		builder.data(table, query -> {
			for (Map.Entry<String, String> value : values.entrySet()) {
				query.update().set(column, value.getValue()).where(Sql.equalTo(name, value.getKey())).execute();
			}
		});
	}
	
	@NonNull
	private static SqlMigration migration(@NonNull Version version, @NonNull String description, @NonNull Step up, @NonNull Step down) {
		return new SqlMigration() {
			@Override
			@NonNull
			public Version version() {
				return version;
			}
			
			@Override
			@NonNull
			public String description() {
				return description;
			}
			
			@Override
			public void up(@NonNull SqlMigrationBuilder builder, @NonNull SqlMigrationSchema schema) throws SqlException {
				up.apply(builder, schema);
			}
			
			@Override
			public void down(@NonNull SqlMigrationBuilder builder, @NonNull SqlMigrationSchema schema) throws SqlException {
				down.apply(builder, schema);
			}
		};
	}
	
	@FunctionalInterface
	private interface Step {
		
		void apply(@NonNull SqlMigrationBuilder builder, @NonNull SqlMigrationSchema schema) throws SqlException;
	}
}
