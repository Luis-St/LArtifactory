package net.luis.artifactory.database;

import net.luis.artifactory.database.entity.*;
import net.luis.utils.io.database.table.*;
import net.luis.utils.io.database.type.SqlTypes;
import net.luis.utils.io.database.type.parameter.SqlParameter;

import java.time.Instant;
import java.util.List;

public final class Tables {
	
	public static final SqlTable<UserEntity> USERS = SqlTable.create(UserEntity.class, "users");
	public static final SqlColumn<UserEntity, String> USER_NAME = USERS.column("username", SqlTypes.STRING.configure(SqlParameter.length(128)), UserEntity::username, col -> col.primaryKey().notNull());
	public static final SqlColumn<UserEntity, String> USER_PASSWORD_HASH = USERS.column("password_hash", SqlTypes.STRING.configure(SqlParameter.length(256)), UserEntity::passwordHash, SqlColumnBuilder::notNull);
	public static final SqlColumn<UserEntity, Boolean> USER_ADMIN = USERS.column("admin", SqlTypes.BOOLEAN, UserEntity::admin, SqlColumnBuilder::notNull);
	public static final SqlColumn<UserEntity, Instant> USER_CREATED_AT = USERS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), UserEntity::createdAt, SqlColumnBuilder::notNull);
	
	public static final SqlTable<UserSecurityEntity> USER_SECURITY = SqlTable.create(UserSecurityEntity.class, "user_security");
	public static final SqlColumn<UserSecurityEntity, String> SECURITY_USERNAME = USER_SECURITY.column("username", SqlTypes.STRING.configure(SqlParameter.length(128)), UserSecurityEntity::username, col -> col.primaryKey().notNull());
	public static final SqlColumn<UserSecurityEntity, String> SECURITY_EMAIL = USER_SECURITY.column("email", SqlTypes.STRING.configure(SqlParameter.length(320)), UserSecurityEntity::email);
	public static final SqlColumn<UserSecurityEntity, String> SECURITY_TOTP_SECRET = USER_SECURITY.column("totp_secret", SqlTypes.STRING.configure(SqlParameter.length(256)), UserSecurityEntity::totpSecret);
	public static final SqlColumn<UserSecurityEntity, Boolean> SECURITY_TOTP_ENABLED = USER_SECURITY.column("totp_enabled", SqlTypes.BOOLEAN, UserSecurityEntity::totpEnabled, SqlColumnBuilder::notNull);
	public static final SqlColumn<UserSecurityEntity, Boolean> SECURITY_EMAIL_MFA_ENABLED = USER_SECURITY.column("email_mfa_enabled", SqlTypes.BOOLEAN, UserSecurityEntity::emailMfaEnabled, SqlColumnBuilder::notNull);
	public static final SqlColumn<UserSecurityEntity, Long> SECURITY_TOTP_LAST_STEP = USER_SECURITY.column("totp_last_step", SqlTypes.LONG, UserSecurityEntity::totpLastStep, SqlColumnBuilder::notNull);
	public static final SqlColumn<UserSecurityEntity, String> SECURITY_RECOVERY_CODES = USER_SECURITY.column("recovery_codes", SqlTypes.TEXT, UserSecurityEntity::recoveryCodes);
	
	public static final SqlTable<MailNotificationEntity> MAIL_NOTIFICATIONS = SqlTable.create(MailNotificationEntity.class, "mail_notifications");
	public static final SqlColumn<MailNotificationEntity, String> NOTIFICATION_ID = MAIL_NOTIFICATIONS.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), MailNotificationEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<MailNotificationEntity, String> NOTIFICATION_USERNAME = MAIL_NOTIFICATIONS.column("username", SqlTypes.STRING.configure(SqlParameter.length(128)), MailNotificationEntity::username, SqlColumnBuilder::notNull);
	public static final SqlColumn<MailNotificationEntity, String> NOTIFICATION_NAME = MAIL_NOTIFICATIONS.column("name", SqlTypes.STRING.configure(SqlParameter.length(128)), MailNotificationEntity::name, SqlColumnBuilder::notNull);
	public static final SqlColumn<MailNotificationEntity, Boolean> NOTIFICATION_ACTIVE = MAIL_NOTIFICATIONS.column("active", SqlTypes.BOOLEAN, MailNotificationEntity::active, SqlColumnBuilder::notNull);
	public static final SqlColumn<MailNotificationEntity, String> NOTIFICATION_EVENTS = MAIL_NOTIFICATIONS.column("events", SqlTypes.TEXT, MailNotificationEntity::events, SqlColumnBuilder::notNull);
	public static final SqlColumn<MailNotificationEntity, String> NOTIFICATION_REPOSITORIES = MAIL_NOTIFICATIONS.column("repositories", SqlTypes.TEXT, MailNotificationEntity::repositories);
	public static final SqlColumn<MailNotificationEntity, Boolean> NOTIFICATION_OWN_CHANGES = MAIL_NOTIFICATIONS.column("own_changes", SqlTypes.BOOLEAN, MailNotificationEntity::ownChanges, SqlColumnBuilder::notNull);
	public static final SqlColumn<MailNotificationEntity, Instant> NOTIFICATION_CREATED_AT = MAIL_NOTIFICATIONS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), MailNotificationEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<MailNotificationEntity, String> NOTIFICATION_DESCRIPTION = MAIL_NOTIFICATIONS.column("description", SqlTypes.TEXT, MailNotificationEntity::description);
	public static final SqlColumn<MailNotificationEntity, String> NOTIFICATION_REPOSITORY_TYPES = MAIL_NOTIFICATIONS.column("repository_types", SqlTypes.TEXT, MailNotificationEntity::repositoryTypes);
	
	public static final SqlTable<TokenEntity> TOKENS = SqlTable.create(TokenEntity.class, "tokens");
	public static final SqlColumn<TokenEntity, String> TOKEN_ID = TOKENS.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), TokenEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<TokenEntity, String> TOKEN_USERNAME = TOKENS.column("username", SqlTypes.STRING.configure(SqlParameter.length(128)), TokenEntity::username, SqlColumnBuilder::notNull);
	public static final SqlColumn<TokenEntity, String> TOKEN_NAME = TOKENS.column("name", SqlTypes.STRING.configure(SqlParameter.length(128)), TokenEntity::name, SqlColumnBuilder::notNull);
	public static final SqlColumn<TokenEntity, String> TOKEN_HASH = TOKENS.column("token_hash", SqlTypes.STRING.configure(SqlParameter.length(64)), TokenEntity::tokenHash, col -> col.notNull().unique());
	public static final SqlColumn<TokenEntity, String> TOKEN_LEVEL = TOKENS.column("level", SqlTypes.STRING.configure(SqlParameter.length(16)), TokenEntity::level, SqlColumnBuilder::notNull);
	public static final SqlColumn<TokenEntity, Instant> TOKEN_CREATED_AT = TOKENS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), TokenEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<TokenEntity, Instant> TOKEN_EXPIRES_AT = TOKENS.column("expires_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), TokenEntity::expiresAt);
	
	public static final SqlTable<TokenMetaEntity> TOKEN_META = SqlTable.create(TokenMetaEntity.class, "token_meta");
	public static final SqlColumn<TokenMetaEntity, String> TOKEN_META_ID = TOKEN_META.column("token_id", SqlTypes.STRING.configure(SqlParameter.length(36)), TokenMetaEntity::tokenId, col -> col.primaryKey().notNull());
	public static final SqlColumn<TokenMetaEntity, String> TOKEN_META_ALLOWED_IPS = TOKEN_META.column("allowed_ips", SqlTypes.TEXT, TokenMetaEntity::allowedIps);
	public static final SqlColumn<TokenMetaEntity, Long> TOKEN_META_RATE_LIMIT = TOKEN_META.column("rate_limit", SqlTypes.LONG, TokenMetaEntity::rateLimit, SqlColumnBuilder::notNull);
	public static final SqlColumn<TokenMetaEntity, Instant> TOKEN_META_LAST_USED_AT = TOKEN_META.column("last_used_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), TokenMetaEntity::lastUsedAt);
	public static final SqlColumn<TokenMetaEntity, String> TOKEN_META_LAST_USED_IP = TOKEN_META.column("last_used_ip", SqlTypes.STRING.configure(SqlParameter.length(64)), TokenMetaEntity::lastUsedIp);
	
	public static final SqlTable<SessionEntity> SESSIONS = SqlTable.create(SessionEntity.class, "sessions");
	public static final SqlColumn<SessionEntity, String> SESSION_ID = SESSIONS.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), SessionEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<SessionEntity, String> SESSION_USERNAME = SESSIONS.column("username", SqlTypes.STRING.configure(SqlParameter.length(128)), SessionEntity::username, SqlColumnBuilder::notNull);
	public static final SqlColumn<SessionEntity, String> SESSION_HASH = SESSIONS.column("secret_hash", SqlTypes.STRING.configure(SqlParameter.length(64)), SessionEntity::secretHash, col -> col.notNull().unique());
	public static final SqlColumn<SessionEntity, Instant> SESSION_CREATED_AT = SESSIONS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SessionEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<SessionEntity, Instant> SESSION_EXPIRES_AT = SESSIONS.column("expires_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SessionEntity::expiresAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<SessionEntity, String> SESSION_LEVEL = SESSIONS.column("level", SqlTypes.STRING.configure(SqlParameter.length(16)), SessionEntity::level);
	public static final SqlColumn<SessionEntity, String> SESSION_TOKEN_ID = SESSIONS.column("token_id", SqlTypes.STRING.configure(SqlParameter.length(36)), SessionEntity::tokenId);
	
	public static final SqlTable<RepositoryEntity> REPOSITORIES = SqlTable.create(RepositoryEntity.class, "repositories");
	public static final SqlColumn<RepositoryEntity, String> REPOSITORY_ID = REPOSITORIES.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), RepositoryEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<RepositoryEntity, String> REPOSITORY_NAME = REPOSITORIES.column("name", SqlTypes.STRING.configure(SqlParameter.length(64)), RepositoryEntity::name, SqlColumnBuilder::notNull);
	public static final SqlColumn<RepositoryEntity, String> REPOSITORY_TYPE = REPOSITORIES.column("type", SqlTypes.STRING.configure(SqlParameter.length(16)), RepositoryEntity::type, SqlColumnBuilder::notNull);
	public static final SqlColumn<RepositoryEntity, String> REPOSITORY_DESCRIPTION = REPOSITORIES.column("description", SqlTypes.TEXT, RepositoryEntity::description);
	public static final SqlColumn<RepositoryEntity, Boolean> REPOSITORY_PUBLIC_READ = REPOSITORIES.column("public_read", SqlTypes.BOOLEAN, RepositoryEntity::publicRead, SqlColumnBuilder::notNull);
	public static final SqlColumn<RepositoryEntity, Boolean> REPOSITORY_ALLOW_REDEPLOY = REPOSITORIES.column("allow_redeploy", SqlTypes.BOOLEAN, RepositoryEntity::allowRedeploy, SqlColumnBuilder::notNull);
	public static final SqlColumn<RepositoryEntity, Instant> REPOSITORY_CREATED_AT = REPOSITORIES.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), RepositoryEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<RepositoryEntity, String> REPOSITORY_MUTABLE_TAGS = REPOSITORIES.column("mutable_tags", SqlTypes.TEXT, RepositoryEntity::mutableTags);
	
	public static final SqlTable<RepositoryKindEntity> REPOSITORY_KINDS = SqlTable.create(RepositoryKindEntity.class, "repository_kinds");
	public static final SqlColumn<RepositoryKindEntity, String> KIND_REPOSITORY = REPOSITORY_KINDS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), RepositoryKindEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<RepositoryKindEntity, String> KIND_KIND = REPOSITORY_KINDS.column("kind", SqlTypes.STRING.configure(SqlParameter.length(16)), RepositoryKindEntity::kind, SqlColumnBuilder::notNull);
	
	/**
	 * The permissions of users before groups and patterns, they are moved into {@link #GRANTS} by the migration 2.2.1.<br>
	 * The table stays part of the baseline, the earlier migrations create an index on it.<br>
	 */
	public static final SqlTable<PermissionEntity> PERMISSIONS = SqlTable.create(PermissionEntity.class, "permissions");
	public static final SqlColumn<PermissionEntity, String> PERMISSION_REPOSITORY = PERMISSIONS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), PermissionEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<PermissionEntity, String> PERMISSION_USERNAME = PERMISSIONS.column("username", SqlTypes.STRING.configure(SqlParameter.length(128)), PermissionEntity::username, col -> col.primaryKey().notNull());
	public static final SqlColumn<PermissionEntity, String> PERMISSION_LEVEL = PERMISSIONS.column("level", SqlTypes.STRING.configure(SqlParameter.length(16)), PermissionEntity::level, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<PermissionEntity> PERMISSION_PK = PERMISSIONS.compositePrimaryKey(PERMISSION_REPOSITORY, PERMISSION_USERNAME);
	
	public static final SqlTable<FileEntity> FILES = SqlTable.create(FileEntity.class, "files");
	public static final SqlColumn<FileEntity, String> FILE_REPOSITORY = FILES.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), FileEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<FileEntity, String> FILE_PATH = FILES.column("path", SqlTypes.STRING.configure(SqlParameter.length(1024)), FileEntity::path, col -> col.primaryKey().notNull());
	public static final SqlColumn<FileEntity, String> FILE_PACKAGE = FILES.column("package_name", SqlTypes.STRING.configure(SqlParameter.length(256)), FileEntity::packageName);
	public static final SqlColumn<FileEntity, String> FILE_VERSION = FILES.column("version", SqlTypes.STRING.configure(SqlParameter.length(128)), FileEntity::version);
	public static final SqlColumn<FileEntity, Long> FILE_SIZE = FILES.column("size", SqlTypes.LONG, FileEntity::size, SqlColumnBuilder::notNull);
	public static final SqlColumn<FileEntity, String> FILE_SHA256 = FILES.column("sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), FileEntity::sha256, SqlColumnBuilder::notNull);
	public static final SqlColumn<FileEntity, String> FILE_SHA1 = FILES.column("sha1", SqlTypes.STRING.configure(SqlParameter.length(40)), FileEntity::sha1, SqlColumnBuilder::notNull);
	public static final SqlColumn<FileEntity, String> FILE_MD5 = FILES.column("md5", SqlTypes.STRING.configure(SqlParameter.length(32)), FileEntity::md5, SqlColumnBuilder::notNull);
	public static final SqlColumn<FileEntity, String> FILE_SHA512 = FILES.column("sha512", SqlTypes.STRING.configure(SqlParameter.length(128)), FileEntity::sha512, SqlColumnBuilder::notNull);
	public static final SqlColumn<FileEntity, String> FILE_CONTENT_TYPE = FILES.column("content_type", SqlTypes.STRING.configure(SqlParameter.length(128)), FileEntity::contentType, SqlColumnBuilder::notNull);
	public static final SqlColumn<FileEntity, String> FILE_METADATA = FILES.column("metadata", SqlTypes.TEXT, FileEntity::metadata);
	public static final SqlColumn<FileEntity, Instant> FILE_CREATED_AT = FILES.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), FileEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<FileEntity, String> FILE_CREATED_BY = FILES.column("created_by", SqlTypes.STRING.configure(SqlParameter.length(128)), FileEntity::createdBy);
	public static final SqlCompositePrimaryKey<FileEntity> FILE_PK = FILES.compositePrimaryKey(FILE_REPOSITORY, FILE_PATH);
	
	public static final SqlTable<PackageVersionEntity> PACKAGE_VERSIONS = SqlTable.create(PackageVersionEntity.class, "package_versions");
	public static final SqlColumn<PackageVersionEntity, String> VERSION_REPOSITORY = PACKAGE_VERSIONS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), PackageVersionEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<PackageVersionEntity, String> VERSION_PACKAGE = PACKAGE_VERSIONS.column("package_name", SqlTypes.STRING.configure(SqlParameter.length(256)), PackageVersionEntity::packageName, col -> col.primaryKey().notNull());
	public static final SqlColumn<PackageVersionEntity, String> VERSION_VERSION = PACKAGE_VERSIONS.column("version", SqlTypes.STRING.configure(SqlParameter.length(128)), PackageVersionEntity::version, col -> col.primaryKey().notNull());
	public static final SqlColumn<PackageVersionEntity, String> VERSION_METADATA = PACKAGE_VERSIONS.column("metadata", SqlTypes.TEXT, PackageVersionEntity::metadata, SqlColumnBuilder::notNull);
	public static final SqlColumn<PackageVersionEntity, Boolean> VERSION_YANKED = PACKAGE_VERSIONS.column("yanked", SqlTypes.BOOLEAN, PackageVersionEntity::yanked, SqlColumnBuilder::notNull);
	public static final SqlColumn<PackageVersionEntity, Instant> VERSION_CREATED_AT = PACKAGE_VERSIONS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), PackageVersionEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<PackageVersionEntity, String> VERSION_CREATED_BY = PACKAGE_VERSIONS.column("created_by", SqlTypes.STRING.configure(SqlParameter.length(128)), PackageVersionEntity::createdBy);
	public static final SqlCompositePrimaryKey<PackageVersionEntity> VERSION_PK = PACKAGE_VERSIONS.compositePrimaryKey(VERSION_REPOSITORY, VERSION_PACKAGE, VERSION_VERSION);
	
	public static final SqlTable<DistTagEntity> DIST_TAGS = SqlTable.create(DistTagEntity.class, "dist_tags");
	public static final SqlColumn<DistTagEntity, String> TAG_REPOSITORY = DIST_TAGS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), DistTagEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<DistTagEntity, String> TAG_PACKAGE = DIST_TAGS.column("package_name", SqlTypes.STRING.configure(SqlParameter.length(256)), DistTagEntity::packageName, col -> col.primaryKey().notNull());
	public static final SqlColumn<DistTagEntity, String> TAG_NAME = DIST_TAGS.column("tag", SqlTypes.STRING.configure(SqlParameter.length(128)), DistTagEntity::tag, col -> col.primaryKey().notNull());
	public static final SqlColumn<DistTagEntity, String> TAG_VERSION = DIST_TAGS.column("version", SqlTypes.STRING.configure(SqlParameter.length(128)), DistTagEntity::version, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<DistTagEntity> TAG_PK = DIST_TAGS.compositePrimaryKey(TAG_REPOSITORY, TAG_PACKAGE, TAG_NAME);
	
	public static final SqlTable<RemoteConfigEntity> REMOTE_REPOSITORIES = SqlTable.create(RemoteConfigEntity.class, "remote_repositories");
	public static final SqlColumn<RemoteConfigEntity, String> REMOTE_REPOSITORY = REMOTE_REPOSITORIES.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), RemoteConfigEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<RemoteConfigEntity, String> REMOTE_URL = REMOTE_REPOSITORIES.column("url", SqlTypes.STRING.configure(SqlParameter.length(1024)), RemoteConfigEntity::url, SqlColumnBuilder::notNull);
	public static final SqlColumn<RemoteConfigEntity, Boolean> REMOTE_CACHE_ENABLED = REMOTE_REPOSITORIES.column("cache_enabled", SqlTypes.BOOLEAN, RemoteConfigEntity::cacheEnabled, SqlColumnBuilder::notNull);
	public static final SqlColumn<RemoteConfigEntity, String> REMOTE_USERNAME = REMOTE_REPOSITORIES.column("username", SqlTypes.STRING.configure(SqlParameter.length(256)), RemoteConfigEntity::username);
	public static final SqlColumn<RemoteConfigEntity, String> REMOTE_PASSWORD = REMOTE_REPOSITORIES.column("password", SqlTypes.TEXT, RemoteConfigEntity::password);
	public static final SqlColumn<RemoteConfigEntity, String> REMOTE_UPSTREAM_KEY = REMOTE_REPOSITORIES.column("upstream_key", SqlTypes.TEXT, RemoteConfigEntity::upstreamKey);
	
	public static final SqlTable<RemoteMetadataEntity> REMOTE_METADATA = SqlTable.create(RemoteMetadataEntity.class, "remote_metadata");
	public static final SqlColumn<RemoteMetadataEntity, String> METADATA_REPOSITORY = REMOTE_METADATA.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), RemoteMetadataEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<RemoteMetadataEntity, String> METADATA_KEY = REMOTE_METADATA.column("metadata_key", SqlTypes.STRING.configure(SqlParameter.length(1024)), RemoteMetadataEntity::key, col -> col.primaryKey().notNull());
	public static final SqlColumn<RemoteMetadataEntity, String> METADATA_CONTENT = REMOTE_METADATA.column("content", SqlTypes.TEXT, RemoteMetadataEntity::content, SqlColumnBuilder::notNull);
	public static final SqlColumn<RemoteMetadataEntity, String> METADATA_CONTENT_TYPE = REMOTE_METADATA.column("content_type", SqlTypes.STRING.configure(SqlParameter.length(256)), RemoteMetadataEntity::contentType);
	public static final SqlColumn<RemoteMetadataEntity, String> METADATA_URL = REMOTE_METADATA.column("url", SqlTypes.STRING.configure(SqlParameter.length(2048)), RemoteMetadataEntity::url, SqlColumnBuilder::notNull);
	public static final SqlColumn<RemoteMetadataEntity, String> METADATA_ETAG = REMOTE_METADATA.column("etag", SqlTypes.STRING.configure(SqlParameter.length(512)), RemoteMetadataEntity::etag);
	public static final SqlColumn<RemoteMetadataEntity, String> METADATA_LAST_MODIFIED = REMOTE_METADATA.column("last_modified", SqlTypes.STRING.configure(SqlParameter.length(128)), RemoteMetadataEntity::lastModified);
	public static final SqlColumn<RemoteMetadataEntity, Instant> METADATA_FETCHED_AT = REMOTE_METADATA.column("fetched_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), RemoteMetadataEntity::fetchedAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<RemoteMetadataEntity> METADATA_PK = REMOTE_METADATA.compositePrimaryKey(METADATA_REPOSITORY, METADATA_KEY);
	
	public static final SqlTable<VirtualMemberEntity> VIRTUAL_MEMBERS = SqlTable.create(VirtualMemberEntity.class, "virtual_members");
	public static final SqlColumn<VirtualMemberEntity, String> VIRTUAL_REPOSITORY = VIRTUAL_MEMBERS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), VirtualMemberEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<VirtualMemberEntity, String> VIRTUAL_MEMBER = VIRTUAL_MEMBERS.column("member", SqlTypes.STRING.configure(SqlParameter.length(64)), VirtualMemberEntity::member, col -> col.primaryKey().notNull());
	public static final SqlColumn<VirtualMemberEntity, Long> VIRTUAL_POSITION = VIRTUAL_MEMBERS.column("position", SqlTypes.LONG, VirtualMemberEntity::position, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<VirtualMemberEntity> VIRTUAL_PK = VIRTUAL_MEMBERS.compositePrimaryKey(VIRTUAL_REPOSITORY, VIRTUAL_MEMBER);
	
	public static final SqlTable<WebhookEntity> WEBHOOKS = SqlTable.create(WebhookEntity.class, "webhooks");
	public static final SqlColumn<WebhookEntity, String> WEBHOOK_ID = WEBHOOKS.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), WebhookEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<WebhookEntity, String> WEBHOOK_REPOSITORY = WEBHOOKS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), WebhookEntity::repository);
	public static final SqlColumn<WebhookEntity, String> WEBHOOK_URL = WEBHOOKS.column("url", SqlTypes.STRING.configure(SqlParameter.length(1024)), WebhookEntity::url, SqlColumnBuilder::notNull);
	public static final SqlColumn<WebhookEntity, String> WEBHOOK_SECRET = WEBHOOKS.column("secret", SqlTypes.TEXT, WebhookEntity::secret);
	public static final SqlColumn<WebhookEntity, String> WEBHOOK_EVENTS = WEBHOOKS.column("events", SqlTypes.TEXT, WebhookEntity::events);
	public static final SqlColumn<WebhookEntity, Boolean> WEBHOOK_ACTIVE = WEBHOOKS.column("active", SqlTypes.BOOLEAN, WebhookEntity::active, SqlColumnBuilder::notNull);
	public static final SqlColumn<WebhookEntity, Instant> WEBHOOK_CREATED_AT = WEBHOOKS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), WebhookEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<WebhookEntity, String> WEBHOOK_CREATED_BY = WEBHOOKS.column("created_by", SqlTypes.STRING.configure(SqlParameter.length(128)), WebhookEntity::createdBy);
	public static final SqlColumn<WebhookEntity, String> WEBHOOK_PAYLOADS = WEBHOOKS.column("payloads", SqlTypes.TEXT, WebhookEntity::payloads);
	public static final SqlColumn<WebhookEntity, String> WEBHOOK_PATHS = WEBHOOKS.column("paths", SqlTypes.TEXT, WebhookEntity::paths);
	
	public static final SqlTable<WebhookDeliveryEntity> WEBHOOK_DELIVERIES = SqlTable.create(WebhookDeliveryEntity.class, "webhook_deliveries");
	public static final SqlColumn<WebhookDeliveryEntity, String> DELIVERY_ID = WEBHOOK_DELIVERIES.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), WebhookDeliveryEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<WebhookDeliveryEntity, String> DELIVERY_WEBHOOK = WEBHOOK_DELIVERIES.column("webhook_id", SqlTypes.STRING.configure(SqlParameter.length(36)), WebhookDeliveryEntity::webhookId, SqlColumnBuilder::notNull);
	public static final SqlColumn<WebhookDeliveryEntity, String> DELIVERY_EVENT = WEBHOOK_DELIVERIES.column("event", SqlTypes.STRING.configure(SqlParameter.length(64)), WebhookDeliveryEntity::event, SqlColumnBuilder::notNull);
	public static final SqlColumn<WebhookDeliveryEntity, String> DELIVERY_REPOSITORY = WEBHOOK_DELIVERIES.column("repository", SqlTypes.STRING.configure(SqlParameter.length(96)), WebhookDeliveryEntity::repository);
	public static final SqlColumn<WebhookDeliveryEntity, Boolean> DELIVERY_SUCCESS = WEBHOOK_DELIVERIES.column("success", SqlTypes.BOOLEAN, WebhookDeliveryEntity::success, SqlColumnBuilder::notNull);
	public static final SqlColumn<WebhookDeliveryEntity, Long> DELIVERY_STATUS = WEBHOOK_DELIVERIES.column("status_code", SqlTypes.LONG, WebhookDeliveryEntity::statusCode, SqlColumnBuilder::notNull);
	public static final SqlColumn<WebhookDeliveryEntity, String> DELIVERY_ERROR = WEBHOOK_DELIVERIES.column("error", SqlTypes.TEXT, WebhookDeliveryEntity::error);
	public static final SqlColumn<WebhookDeliveryEntity, Instant> DELIVERY_CREATED_AT = WEBHOOK_DELIVERIES.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), WebhookDeliveryEntity::createdAt, SqlColumnBuilder::notNull);
	
	public static final SqlTable<AuditEntity> AUDIT_LOG = SqlTable.create(AuditEntity.class, "audit_log");
	public static final SqlColumn<AuditEntity, String> AUDIT_ID = AUDIT_LOG.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), AuditEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<AuditEntity, Instant> AUDIT_TIMESTAMP = AUDIT_LOG.column("timestamp", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), AuditEntity::timestamp, SqlColumnBuilder::notNull);
	public static final SqlColumn<AuditEntity, String> AUDIT_ACTOR = AUDIT_LOG.column("actor", SqlTypes.STRING.configure(SqlParameter.length(128)), AuditEntity::actor);
	public static final SqlColumn<AuditEntity, String> AUDIT_ACTION = AUDIT_LOG.column("action", SqlTypes.STRING.configure(SqlParameter.length(64)), AuditEntity::action, SqlColumnBuilder::notNull);
	public static final SqlColumn<AuditEntity, String> AUDIT_REPOSITORY = AUDIT_LOG.column("repository", SqlTypes.STRING.configure(SqlParameter.length(96)), AuditEntity::repository);
	public static final SqlColumn<AuditEntity, String> AUDIT_TARGET = AUDIT_LOG.column("target", SqlTypes.STRING.configure(SqlParameter.length(1024)), AuditEntity::target);
	public static final SqlColumn<AuditEntity, String> AUDIT_IP = AUDIT_LOG.column("ip", SqlTypes.STRING.configure(SqlParameter.length(64)), AuditEntity::ip);
	public static final SqlColumn<AuditEntity, String> AUDIT_DETAIL = AUDIT_LOG.column("detail", SqlTypes.TEXT, AuditEntity::detail);
	
	public static final SqlTable<InstanceSettingEntity> INSTANCE_SETTINGS = SqlTable.create(InstanceSettingEntity.class, "instance_settings");
	public static final SqlColumn<InstanceSettingEntity, String> SETTING_KEY = INSTANCE_SETTINGS.column("setting_key", SqlTypes.STRING.configure(SqlParameter.length(128)), InstanceSettingEntity::key, col -> col.primaryKey().notNull());
	public static final SqlColumn<InstanceSettingEntity, String> SETTING_VALUE = INSTANCE_SETTINGS.column("setting_value", SqlTypes.TEXT, InstanceSettingEntity::value, SqlColumnBuilder::notNull);
	public static final SqlColumn<InstanceSettingEntity, Instant> SETTING_UPDATED_AT = INSTANCE_SETTINGS.column("updated_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), InstanceSettingEntity::updatedAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<InstanceSettingEntity, String> SETTING_UPDATED_BY = INSTANCE_SETTINGS.column("updated_by", SqlTypes.STRING.configure(SqlParameter.length(128)), InstanceSettingEntity::updatedBy);
	
	public static final SqlTable<RepositorySettingEntity> REPOSITORY_SETTINGS = SqlTable.create(RepositorySettingEntity.class, "repository_settings");
	public static final SqlColumn<RepositorySettingEntity, String> REPOSITORY_SETTING_REPOSITORY = REPOSITORY_SETTINGS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), RepositorySettingEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<RepositorySettingEntity, String> REPOSITORY_SETTING_KEY = REPOSITORY_SETTINGS.column("setting_key", SqlTypes.STRING.configure(SqlParameter.length(128)), RepositorySettingEntity::key, col -> col.primaryKey().notNull());
	public static final SqlColumn<RepositorySettingEntity, String> REPOSITORY_SETTING_VALUE = REPOSITORY_SETTINGS.column("setting_value", SqlTypes.TEXT, RepositorySettingEntity::value, SqlColumnBuilder::notNull);
	public static final SqlColumn<RepositorySettingEntity, Instant> REPOSITORY_SETTING_UPDATED_AT = REPOSITORY_SETTINGS.column("updated_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), RepositorySettingEntity::updatedAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<RepositorySettingEntity, String> REPOSITORY_SETTING_UPDATED_BY = REPOSITORY_SETTINGS.column("updated_by", SqlTypes.STRING.configure(SqlParameter.length(128)), RepositorySettingEntity::updatedBy);
	public static final SqlCompositePrimaryKey<RepositorySettingEntity> REPOSITORY_SETTING_PK = REPOSITORY_SETTINGS.compositePrimaryKey(REPOSITORY_SETTING_REPOSITORY, REPOSITORY_SETTING_KEY);
	
	public static final SqlTable<JobRunEntity> JOB_RUNS = SqlTable.create(JobRunEntity.class, "job_runs");
	public static final SqlColumn<JobRunEntity, String> JOB_RUN_JOB = JOB_RUNS.column("job", SqlTypes.STRING.configure(SqlParameter.length(64)), JobRunEntity::job, col -> col.primaryKey().notNull());
	public static final SqlColumn<JobRunEntity, Instant> JOB_RUN_STARTED_AT = JOB_RUNS.column("started_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), JobRunEntity::startedAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<JobRunEntity, Instant> JOB_RUN_FINISHED_AT = JOB_RUNS.column("finished_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), JobRunEntity::finishedAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<JobRunEntity, Boolean> JOB_RUN_SUCCESS = JOB_RUNS.column("success", SqlTypes.BOOLEAN, JobRunEntity::success, SqlColumnBuilder::notNull);
	public static final SqlColumn<JobRunEntity, String> JOB_RUN_SUMMARY = JOB_RUNS.column("summary", SqlTypes.TEXT, JobRunEntity::summary);
	public static final SqlColumn<JobRunEntity, String> JOB_RUN_ERROR = JOB_RUNS.column("error", SqlTypes.TEXT, JobRunEntity::error);
	public static final SqlColumn<JobRunEntity, String> JOB_RUN_TRIGGER = JOB_RUNS.column("trigger", SqlTypes.STRING.configure(SqlParameter.length(128)), JobRunEntity::trigger, SqlColumnBuilder::notNull);
	
	public static final SqlTable<DownloadStatsEntity> DOWNLOAD_STATS = SqlTable.create(DownloadStatsEntity.class, "download_stats");
	public static final SqlColumn<DownloadStatsEntity, String> DOWNLOAD_REPOSITORY = DOWNLOAD_STATS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), DownloadStatsEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<DownloadStatsEntity, String> DOWNLOAD_PATH = DOWNLOAD_STATS.column("path", SqlTypes.STRING.configure(SqlParameter.length(1024)), DownloadStatsEntity::path, col -> col.primaryKey().notNull());
	public static final SqlColumn<DownloadStatsEntity, Long> DOWNLOAD_COUNT = DOWNLOAD_STATS.column("download_count", SqlTypes.LONG, DownloadStatsEntity::count, SqlColumnBuilder::notNull);
	public static final SqlColumn<DownloadStatsEntity, Instant> DOWNLOAD_LAST_AT = DOWNLOAD_STATS.column("last_downloaded_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), DownloadStatsEntity::lastDownloadedAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<DownloadStatsEntity> DOWNLOAD_PK = DOWNLOAD_STATS.compositePrimaryKey(DOWNLOAD_REPOSITORY, DOWNLOAD_PATH);
	
	public static final SqlTable<CacheAccessEntity> CACHE_ACCESSES = SqlTable.create(CacheAccessEntity.class, "cache_accesses");
	public static final SqlColumn<CacheAccessEntity, String> ACCESS_REPOSITORY = CACHE_ACCESSES.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), CacheAccessEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<CacheAccessEntity, String> ACCESS_PATH = CACHE_ACCESSES.column("path", SqlTypes.STRING.configure(SqlParameter.length(1024)), CacheAccessEntity::path, col -> col.primaryKey().notNull());
	public static final SqlColumn<CacheAccessEntity, Instant> ACCESS_LAST_AT = CACHE_ACCESSES.column("last_accessed_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), CacheAccessEntity::lastAccessedAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<CacheAccessEntity> ACCESS_PK = CACHE_ACCESSES.compositePrimaryKey(ACCESS_REPOSITORY, ACCESS_PATH);
	
	public static final SqlTable<GroupEntity> GROUPS = SqlTable.create(GroupEntity.class, "user_groups");
	public static final SqlColumn<GroupEntity, String> GROUP_NAME = GROUPS.column("name", SqlTypes.STRING.configure(SqlParameter.length(128)), GroupEntity::name, col -> col.primaryKey().notNull());
	public static final SqlColumn<GroupEntity, String> GROUP_DESCRIPTION = GROUPS.column("description", SqlTypes.TEXT, GroupEntity::description);
	public static final SqlColumn<GroupEntity, Instant> GROUP_CREATED_AT = GROUPS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), GroupEntity::createdAt, SqlColumnBuilder::notNull);
	
	public static final SqlTable<GroupMemberEntity> GROUP_MEMBERS = SqlTable.create(GroupMemberEntity.class, "group_members");
	public static final SqlColumn<GroupMemberEntity, String> MEMBER_GROUP = GROUP_MEMBERS.column("group_name", SqlTypes.STRING.configure(SqlParameter.length(128)), GroupMemberEntity::group, col -> col.primaryKey().notNull());
	public static final SqlColumn<GroupMemberEntity, String> MEMBER_USERNAME = GROUP_MEMBERS.column("username", SqlTypes.STRING.configure(SqlParameter.length(128)), GroupMemberEntity::username, col -> col.primaryKey().notNull());
	public static final SqlCompositePrimaryKey<GroupMemberEntity> MEMBER_PK = GROUP_MEMBERS.compositePrimaryKey(MEMBER_GROUP, MEMBER_USERNAME);
	
	public static final SqlTable<GrantEntity> GRANTS = SqlTable.create(GrantEntity.class, "access_grants");
	public static final SqlColumn<GrantEntity, String> GRANT_REPOSITORY = GRANTS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), GrantEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<GrantEntity, String> GRANT_SUBJECT_TYPE = GRANTS.column("subject_type", SqlTypes.STRING.configure(SqlParameter.length(16)), GrantEntity::subjectType, col -> col.primaryKey().notNull());
	public static final SqlColumn<GrantEntity, String> GRANT_SUBJECT = GRANTS.column("subject", SqlTypes.STRING.configure(SqlParameter.length(128)), GrantEntity::subject, col -> col.primaryKey().notNull());
	public static final SqlColumn<GrantEntity, String> GRANT_PATTERN = GRANTS.column("pattern", SqlTypes.STRING.configure(SqlParameter.length(256)), GrantEntity::pattern, col -> col.primaryKey().notNull());
	public static final SqlColumn<GrantEntity, String> GRANT_LEVEL = GRANTS.column("level", SqlTypes.STRING.configure(SqlParameter.length(16)), GrantEntity::level, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<GrantEntity> GRANT_PK = GRANTS.compositePrimaryKey(GRANT_REPOSITORY, GRANT_SUBJECT_TYPE, GRANT_SUBJECT, GRANT_PATTERN);
	
	public static final SqlTable<PackageDocumentEntity> PACKAGE_DOCUMENTS = SqlTable.create(PackageDocumentEntity.class, "package_documents");
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_REPOSITORY = PACKAGE_DOCUMENTS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), PackageDocumentEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_PACKAGE = PACKAGE_DOCUMENTS.column("package_name", SqlTypes.STRING.configure(SqlParameter.length(256)), PackageDocumentEntity::packageName, col -> col.primaryKey().notNull());
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_VERSION = PACKAGE_DOCUMENTS.column("version", SqlTypes.STRING.configure(SqlParameter.length(128)), PackageDocumentEntity::version, col -> col.primaryKey().notNull());
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_FINGERPRINT = PACKAGE_DOCUMENTS.column("fingerprint", SqlTypes.STRING.configure(SqlParameter.length(64)), PackageDocumentEntity::fingerprint, SqlColumnBuilder::notNull);
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_README_NAME = PACKAGE_DOCUMENTS.column("readme_name", SqlTypes.STRING.configure(SqlParameter.length(256)), PackageDocumentEntity::readmeName);
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_README_FORMAT = PACKAGE_DOCUMENTS.column("readme_format", SqlTypes.STRING.configure(SqlParameter.length(16)), PackageDocumentEntity::readmeFormat);
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_README = PACKAGE_DOCUMENTS.column("readme", SqlTypes.TEXT, PackageDocumentEntity::readme);
	public static final SqlColumn<PackageDocumentEntity, Boolean> DOCUMENT_README_TRUNCATED = PACKAGE_DOCUMENTS.column("readme_truncated", SqlTypes.BOOLEAN, PackageDocumentEntity::readmeTruncated, SqlColumnBuilder::notNull);
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_LICENSE_NAME = PACKAGE_DOCUMENTS.column("license_name", SqlTypes.STRING.configure(SqlParameter.length(256)), PackageDocumentEntity::licenseName);
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_LICENSE_FORMAT = PACKAGE_DOCUMENTS.column("license_format", SqlTypes.STRING.configure(SqlParameter.length(16)), PackageDocumentEntity::licenseFormat);
	public static final SqlColumn<PackageDocumentEntity, String> DOCUMENT_LICENSE = PACKAGE_DOCUMENTS.column("license", SqlTypes.TEXT, PackageDocumentEntity::license);
	public static final SqlColumn<PackageDocumentEntity, Boolean> DOCUMENT_LICENSE_TRUNCATED = PACKAGE_DOCUMENTS.column("license_truncated", SqlTypes.BOOLEAN, PackageDocumentEntity::licenseTruncated, SqlColumnBuilder::notNull);
	public static final SqlColumn<PackageDocumentEntity, Instant> DOCUMENT_EXTRACTED_AT = PACKAGE_DOCUMENTS.column("extracted_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), PackageDocumentEntity::extractedAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<PackageDocumentEntity> DOCUMENT_PK = PACKAGE_DOCUMENTS.compositePrimaryKey(DOCUMENT_REPOSITORY, DOCUMENT_PACKAGE, DOCUMENT_VERSION);
	
	public static final SqlTable<StorageLocationEntity> STORAGE_LOCATIONS = SqlTable.create(StorageLocationEntity.class, "storage_locations");
	public static final SqlColumn<StorageLocationEntity, String> LOCATION_ID = STORAGE_LOCATIONS.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), StorageLocationEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<StorageLocationEntity, String> LOCATION_NAME = STORAGE_LOCATIONS.column("name", SqlTypes.STRING.configure(SqlParameter.length(64)), StorageLocationEntity::name, col -> col.unique().notNull());
	public static final SqlColumn<StorageLocationEntity, String> LOCATION_TYPE = STORAGE_LOCATIONS.column("type", SqlTypes.STRING.configure(SqlParameter.length(16)), StorageLocationEntity::type, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageLocationEntity, String> LOCATION_CONFIG = STORAGE_LOCATIONS.column("config", SqlTypes.TEXT, StorageLocationEntity::config, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageLocationEntity, String> LOCATION_STATE = STORAGE_LOCATIONS.column("state", SqlTypes.STRING.configure(SqlParameter.length(16)), StorageLocationEntity::state, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageLocationEntity, Boolean> LOCATION_WRITE_TARGET = STORAGE_LOCATIONS.column("write_target", SqlTypes.BOOLEAN, StorageLocationEntity::writeTarget, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageLocationEntity, Instant> LOCATION_CREATED_AT = STORAGE_LOCATIONS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), StorageLocationEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageLocationEntity, String> LOCATION_CREATED_BY = STORAGE_LOCATIONS.column("created_by", SqlTypes.STRING.configure(SqlParameter.length(128)), StorageLocationEntity::createdBy);
	public static final SqlColumn<StorageLocationEntity, String> LOCATION_MARKER = STORAGE_LOCATIONS.column("marker", SqlTypes.STRING.configure(SqlParameter.length(36)), StorageLocationEntity::marker, SqlColumnBuilder::notNull);
	
	public static final SqlTable<BlobEntity> BLOBS = SqlTable.create(BlobEntity.class, "blobs");
	public static final SqlColumn<BlobEntity, String> BLOB_SHA256 = BLOBS.column("sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), BlobEntity::sha256, col -> col.primaryKey().notNull());
	public static final SqlColumn<BlobEntity, String> BLOB_LOCATION = BLOBS.column("location", SqlTypes.STRING.configure(SqlParameter.length(36)), BlobEntity::location, SqlColumnBuilder::notNull);
	public static final SqlColumn<BlobEntity, Long> BLOB_SIZE = BLOBS.column("size", SqlTypes.LONG, BlobEntity::size, SqlColumnBuilder::notNull);
	public static final SqlColumn<BlobEntity, Instant> BLOB_STORED_AT = BLOBS.column("stored_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), BlobEntity::storedAt, SqlColumnBuilder::notNull);
	
	public static final SqlTable<BlobDeletionEntity> BLOB_DELETIONS = SqlTable.create(BlobDeletionEntity.class, "blob_deletions");
	public static final SqlColumn<BlobDeletionEntity, String> BLOB_DELETION_SHA256 = BLOB_DELETIONS.column("sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), BlobDeletionEntity::sha256, col -> col.primaryKey().notNull());
	public static final SqlColumn<BlobDeletionEntity, String> BLOB_DELETION_LOCATION = BLOB_DELETIONS.column("location", SqlTypes.STRING.configure(SqlParameter.length(36)), BlobDeletionEntity::location, col -> col.primaryKey().notNull());
	public static final SqlColumn<BlobDeletionEntity, Instant> BLOB_DELETION_DUE_AT = BLOB_DELETIONS.column("due_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), BlobDeletionEntity::dueAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<BlobDeletionEntity> BLOB_DELETION_PK = BLOB_DELETIONS.compositePrimaryKey(BLOB_DELETION_SHA256, BLOB_DELETION_LOCATION);
	
	public static final SqlTable<StorageMigrationEntity> STORAGE_MIGRATIONS = SqlTable.create(StorageMigrationEntity.class, "storage_migrations");
	public static final SqlColumn<StorageMigrationEntity, String> MIGRATION_ID = STORAGE_MIGRATIONS.column("id", SqlTypes.STRING.configure(SqlParameter.length(36)), StorageMigrationEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<StorageMigrationEntity, String> MIGRATION_SOURCE = STORAGE_MIGRATIONS.column("source", SqlTypes.STRING.configure(SqlParameter.length(36)), StorageMigrationEntity::source, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, String> MIGRATION_TARGET = STORAGE_MIGRATIONS.column("target", SqlTypes.STRING.configure(SqlParameter.length(36)), StorageMigrationEntity::target, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, String> MIGRATION_STATE = STORAGE_MIGRATIONS.column("state", SqlTypes.STRING.configure(SqlParameter.length(16)), StorageMigrationEntity::state, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, String> MIGRATION_SOURCE_STATE = STORAGE_MIGRATIONS.column("source_state", SqlTypes.STRING.configure(SqlParameter.length(16)), StorageMigrationEntity::sourceState, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, Long> MIGRATION_TOTAL_BLOBS = STORAGE_MIGRATIONS.column("total_blobs", SqlTypes.LONG, StorageMigrationEntity::totalBlobs, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, Long> MIGRATION_TOTAL_BYTES = STORAGE_MIGRATIONS.column("total_bytes", SqlTypes.LONG, StorageMigrationEntity::totalBytes, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, Long> MIGRATION_MOVED_BLOBS = STORAGE_MIGRATIONS.column("moved_blobs", SqlTypes.LONG, StorageMigrationEntity::movedBlobs, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, Long> MIGRATION_MOVED_BYTES = STORAGE_MIGRATIONS.column("moved_bytes", SqlTypes.LONG, StorageMigrationEntity::movedBytes, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, Long> MIGRATION_FAILED_BLOBS = STORAGE_MIGRATIONS.column("failed_blobs", SqlTypes.LONG, StorageMigrationEntity::failedBlobs, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, String> MIGRATION_LAST_ERROR = STORAGE_MIGRATIONS.column("last_error", SqlTypes.TEXT, StorageMigrationEntity::lastError);
	public static final SqlColumn<StorageMigrationEntity, Boolean> MIGRATION_VERIFY = STORAGE_MIGRATIONS.column("verify", SqlTypes.BOOLEAN, StorageMigrationEntity::verify, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, String> MIGRATION_CREATED_BY = STORAGE_MIGRATIONS.column("created_by", SqlTypes.STRING.configure(SqlParameter.length(128)), StorageMigrationEntity::createdBy);
	public static final SqlColumn<StorageMigrationEntity, Instant> MIGRATION_CREATED_AT = STORAGE_MIGRATIONS.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), StorageMigrationEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageMigrationEntity, Instant> MIGRATION_STARTED_AT = STORAGE_MIGRATIONS.column("started_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), StorageMigrationEntity::startedAt);
	public static final SqlColumn<StorageMigrationEntity, Instant> MIGRATION_FINISHED_AT = STORAGE_MIGRATIONS.column("finished_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), StorageMigrationEntity::finishedAt);
	
	public static final SqlTable<StorageSweepEntity> STORAGE_SWEEPS = SqlTable.create(StorageSweepEntity.class, "storage_sweeps");
	public static final SqlColumn<StorageSweepEntity, String> SWEEP_LOCATION = STORAGE_SWEEPS.column("location", SqlTypes.STRING.configure(SqlParameter.length(36)), StorageSweepEntity::location, col -> col.primaryKey().notNull());
	public static final SqlColumn<StorageSweepEntity, String> SWEEP_NEXT_PREFIX = STORAGE_SWEEPS.column("next_prefix", SqlTypes.STRING.configure(SqlParameter.length(2)), StorageSweepEntity::nextPrefix);
	public static final SqlColumn<StorageSweepEntity, Boolean> SWEEP_REQUESTED = STORAGE_SWEEPS.column("requested", SqlTypes.BOOLEAN, StorageSweepEntity::requested, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageSweepEntity, Instant> SWEEP_STARTED_AT = STORAGE_SWEEPS.column("started_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), StorageSweepEntity::startedAt);
	public static final SqlColumn<StorageSweepEntity, Instant> SWEEP_FINISHED_AT = STORAGE_SWEEPS.column("finished_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), StorageSweepEntity::finishedAt);
	public static final SqlColumn<StorageSweepEntity, Long> SWEEP_DELETED_BLOBS = STORAGE_SWEEPS.column("deleted_blobs", SqlTypes.LONG, StorageSweepEntity::deletedBlobs, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageSweepEntity, Long> SWEEP_MISSING_BLOBS = STORAGE_SWEEPS.column("missing_blobs", SqlTypes.LONG, StorageSweepEntity::missingBlobs, SqlColumnBuilder::notNull);
	public static final SqlColumn<StorageSweepEntity, Long> SWEEP_DELETED_PARTS = STORAGE_SWEEPS.column("deleted_parts", SqlTypes.LONG, StorageSweepEntity::deletedParts, SqlColumnBuilder::notNull);
	
	public static final SqlTable<TrustedKeyEntity> TRUSTED_KEYS = SqlTable.create(TrustedKeyEntity.class, "trusted_keys");
	public static final SqlColumn<TrustedKeyEntity, String> TRUSTED_KEY_REPOSITORY = TRUSTED_KEYS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), TrustedKeyEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<TrustedKeyEntity, String> TRUSTED_KEY_FINGERPRINT = TRUSTED_KEYS.column("fingerprint", SqlTypes.STRING.configure(SqlParameter.length(128)), TrustedKeyEntity::fingerprint, col -> col.primaryKey().notNull());
	public static final SqlColumn<TrustedKeyEntity, String> TRUSTED_KEY_KIND = TRUSTED_KEYS.column("kind", SqlTypes.STRING.configure(SqlParameter.length(16)), TrustedKeyEntity::kind, SqlColumnBuilder::notNull);
	public static final SqlColumn<TrustedKeyEntity, String> TRUSTED_KEY_KEY = TRUSTED_KEYS.column("key_text", SqlTypes.TEXT, TrustedKeyEntity::key, SqlColumnBuilder::notNull);
	public static final SqlColumn<TrustedKeyEntity, String> TRUSTED_KEY_USER_IDS = TRUSTED_KEYS.column("user_ids", SqlTypes.TEXT, TrustedKeyEntity::userIds);
	public static final SqlColumn<TrustedKeyEntity, Instant> TRUSTED_KEY_EXPIRES_AT = TRUSTED_KEYS.column("expires_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), TrustedKeyEntity::expiresAt);
	public static final SqlColumn<TrustedKeyEntity, Instant> TRUSTED_KEY_ADDED_AT = TRUSTED_KEYS.column("added_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), TrustedKeyEntity::addedAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<TrustedKeyEntity, String> TRUSTED_KEY_ADDED_BY = TRUSTED_KEYS.column("added_by", SqlTypes.STRING.configure(SqlParameter.length(128)), TrustedKeyEntity::addedBy);
	public static final SqlCompositePrimaryKey<TrustedKeyEntity> TRUSTED_KEY_PK = TRUSTED_KEYS.compositePrimaryKey(TRUSTED_KEY_REPOSITORY, TRUSTED_KEY_FINGERPRINT);
	
	public static final SqlTable<GeneratedSignatureEntity> GENERATED_SIGNATURES = SqlTable.create(GeneratedSignatureEntity.class, "generated_signatures");
	public static final SqlColumn<GeneratedSignatureEntity, String> GENERATED_REPOSITORY = GENERATED_SIGNATURES.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), GeneratedSignatureEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<GeneratedSignatureEntity, String> GENERATED_PATH = GENERATED_SIGNATURES.column("path", SqlTypes.STRING.configure(SqlParameter.length(1024)), GeneratedSignatureEntity::path, col -> col.primaryKey().notNull());
	public static final SqlColumn<GeneratedSignatureEntity, String> GENERATED_SHA256 = GENERATED_SIGNATURES.column("sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), GeneratedSignatureEntity::sha256, SqlColumnBuilder::notNull);
	public static final SqlColumn<GeneratedSignatureEntity, String> GENERATED_FINGERPRINT = GENERATED_SIGNATURES.column("fingerprint", SqlTypes.STRING.configure(SqlParameter.length(128)), GeneratedSignatureEntity::fingerprint, SqlColumnBuilder::notNull);
	public static final SqlColumn<GeneratedSignatureEntity, String> GENERATED_SIGNATURE = GENERATED_SIGNATURES.column("signature", SqlTypes.TEXT, GeneratedSignatureEntity::signature, SqlColumnBuilder::notNull);
	public static final SqlColumn<GeneratedSignatureEntity, Instant> GENERATED_CREATED_AT = GENERATED_SIGNATURES.column("created_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), GeneratedSignatureEntity::createdAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<GeneratedSignatureEntity> GENERATED_PK = GENERATED_SIGNATURES.compositePrimaryKey(GENERATED_REPOSITORY, GENERATED_PATH);
	
	public static final SqlTable<SignatureCheckEntity> SIGNATURE_CHECKS = SqlTable.create(SignatureCheckEntity.class, "signature_checks");
	public static final SqlColumn<SignatureCheckEntity, String> CHECK_REPOSITORY = SIGNATURE_CHECKS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), SignatureCheckEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<SignatureCheckEntity, String> CHECK_PATH = SIGNATURE_CHECKS.column("path", SqlTypes.STRING.configure(SqlParameter.length(1024)), SignatureCheckEntity::path, col -> col.primaryKey().notNull());
	public static final SqlColumn<SignatureCheckEntity, String> CHECK_STATE = SIGNATURE_CHECKS.column("state", SqlTypes.STRING.configure(SqlParameter.length(64)), SignatureCheckEntity::state, SqlColumnBuilder::notNull);
	public static final SqlColumn<SignatureCheckEntity, String> CHECK_STATUS = SIGNATURE_CHECKS.column("status", SqlTypes.STRING.configure(SqlParameter.length(16)), SignatureCheckEntity::status, SqlColumnBuilder::notNull);
	public static final SqlColumn<SignatureCheckEntity, String> CHECK_RESULT = SIGNATURE_CHECKS.column("result", SqlTypes.TEXT, SignatureCheckEntity::result, SqlColumnBuilder::notNull);
	public static final SqlColumn<SignatureCheckEntity, Instant> CHECK_CHECKED_AT = SIGNATURE_CHECKS.column("checked_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), SignatureCheckEntity::checkedAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<SignatureCheckEntity> CHECK_PK = SIGNATURE_CHECKS.compositePrimaryKey(CHECK_REPOSITORY, CHECK_PATH);
	
	public static final SqlTable<BlobCheckEntity> BLOB_CHECKS = SqlTable.create(BlobCheckEntity.class, "blob_checks");
	public static final SqlColumn<BlobCheckEntity, String> BLOB_CHECK_SHA256 = BLOB_CHECKS.column("sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), BlobCheckEntity::sha256, col -> col.primaryKey().notNull());
	public static final SqlColumn<BlobCheckEntity, String> BLOB_CHECK_STATUS = BLOB_CHECKS.column("status", SqlTypes.STRING.configure(SqlParameter.length(16)), BlobCheckEntity::status, SqlColumnBuilder::notNull);
	public static final SqlColumn<BlobCheckEntity, Long> BLOB_CHECK_SIZE = BLOB_CHECKS.column("size", SqlTypes.LONG, BlobCheckEntity::size);
	public static final SqlColumn<BlobCheckEntity, String> BLOB_CHECK_ACTUAL_SHA256 = BLOB_CHECKS.column("actual_sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), BlobCheckEntity::actualSha256);
	public static final SqlColumn<BlobCheckEntity, Instant> BLOB_CHECK_CHECKED_AT = BLOB_CHECKS.column("checked_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), BlobCheckEntity::checkedAt, SqlColumnBuilder::notNull);
	
	public static final SqlTable<IntegrityProblemEntity> INTEGRITY_PROBLEMS = SqlTable.create(IntegrityProblemEntity.class, "integrity_problems");
	public static final SqlColumn<IntegrityProblemEntity, String> PROBLEM_REPOSITORY = INTEGRITY_PROBLEMS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), IntegrityProblemEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<IntegrityProblemEntity, String> PROBLEM_PATH = INTEGRITY_PROBLEMS.column("path", SqlTypes.STRING.configure(SqlParameter.length(1024)), IntegrityProblemEntity::path, col -> col.primaryKey().notNull());
	public static final SqlColumn<IntegrityProblemEntity, String> PROBLEM_SHA256 = INTEGRITY_PROBLEMS.column("sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), IntegrityProblemEntity::sha256, SqlColumnBuilder::notNull);
	public static final SqlColumn<IntegrityProblemEntity, String> PROBLEM_KIND = INTEGRITY_PROBLEMS.column("kind", SqlTypes.STRING.configure(SqlParameter.length(16)), IntegrityProblemEntity::kind, SqlColumnBuilder::notNull);
	public static final SqlColumn<IntegrityProblemEntity, Long> PROBLEM_EXPECTED_SIZE = INTEGRITY_PROBLEMS.column("expected_size", SqlTypes.LONG, IntegrityProblemEntity::expectedSize, SqlColumnBuilder::notNull);
	public static final SqlColumn<IntegrityProblemEntity, Long> PROBLEM_ACTUAL_SIZE = INTEGRITY_PROBLEMS.column("actual_size", SqlTypes.LONG, IntegrityProblemEntity::actualSize);
	public static final SqlColumn<IntegrityProblemEntity, String> PROBLEM_ACTUAL_SHA256 = INTEGRITY_PROBLEMS.column("actual_sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), IntegrityProblemEntity::actualSha256);
	public static final SqlColumn<IntegrityProblemEntity, Instant> PROBLEM_DETECTED_AT = INTEGRITY_PROBLEMS.column("detected_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), IntegrityProblemEntity::detectedAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<IntegrityProblemEntity, Instant> PROBLEM_CHECKED_AT = INTEGRITY_PROBLEMS.column("checked_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), IntegrityProblemEntity::checkedAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<IntegrityProblemEntity> PROBLEM_PK = INTEGRITY_PROBLEMS.compositePrimaryKey(PROBLEM_REPOSITORY, PROBLEM_PATH);
	
	public static final SqlTable<OsvVulnerabilityEntity> OSV_VULNERABILITIES = SqlTable.create(OsvVulnerabilityEntity.class, "osv_vulnerabilities");
	public static final SqlColumn<OsvVulnerabilityEntity, String> OSV_ID = OSV_VULNERABILITIES.column("id", SqlTypes.STRING.configure(SqlParameter.length(128)), OsvVulnerabilityEntity::id, col -> col.primaryKey().notNull());
	public static final SqlColumn<OsvVulnerabilityEntity, String> OSV_MODIFIED = OSV_VULNERABILITIES.column("modified", SqlTypes.STRING.configure(SqlParameter.length(64)), OsvVulnerabilityEntity::modified, SqlColumnBuilder::notNull);
	public static final SqlColumn<OsvVulnerabilityEntity, String> OSV_DATA = OSV_VULNERABILITIES.column("data", SqlTypes.TEXT, OsvVulnerabilityEntity::data, SqlColumnBuilder::notNull);
	public static final SqlColumn<OsvVulnerabilityEntity, Instant> OSV_FETCHED_AT = OSV_VULNERABILITIES.column("fetched_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), OsvVulnerabilityEntity::fetchedAt, SqlColumnBuilder::notNull);
	
	public static final SqlTable<VulnerabilityScanEntity> VULNERABILITY_SCANS = SqlTable.create(VulnerabilityScanEntity.class, "vulnerability_scans");
	public static final SqlColumn<VulnerabilityScanEntity, String> SCAN_REPOSITORY = VULNERABILITY_SCANS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), VulnerabilityScanEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<VulnerabilityScanEntity, String> SCAN_PACKAGE = VULNERABILITY_SCANS.column("package_name", SqlTypes.STRING.configure(SqlParameter.length(256)), VulnerabilityScanEntity::packageName, col -> col.primaryKey().notNull());
	public static final SqlColumn<VulnerabilityScanEntity, String> SCAN_VERSION = VULNERABILITY_SCANS.column("version", SqlTypes.STRING.configure(SqlParameter.length(128)), VulnerabilityScanEntity::version, col -> col.primaryKey().notNull());
	public static final SqlColumn<VulnerabilityScanEntity, String> SCAN_ECOSYSTEM = VULNERABILITY_SCANS.column("ecosystem", SqlTypes.STRING.configure(SqlParameter.length(64)), VulnerabilityScanEntity::ecosystem);
	public static final SqlColumn<VulnerabilityScanEntity, Instant> SCAN_SCANNED_AT = VULNERABILITY_SCANS.column("scanned_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), VulnerabilityScanEntity::scannedAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<VulnerabilityScanEntity> SCAN_PK = VULNERABILITY_SCANS.compositePrimaryKey(SCAN_REPOSITORY, SCAN_PACKAGE, SCAN_VERSION);
	
	public static final SqlTable<VulnerabilityFindingEntity> VULNERABILITY_FINDINGS = SqlTable.create(VulnerabilityFindingEntity.class, "vulnerability_findings");
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_REPOSITORY = VULNERABILITY_FINDINGS.column("repository", SqlTypes.STRING.configure(SqlParameter.length(64)), VulnerabilityFindingEntity::repository, col -> col.primaryKey().notNull());
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_PACKAGE = VULNERABILITY_FINDINGS.column("package_name", SqlTypes.STRING.configure(SqlParameter.length(256)), VulnerabilityFindingEntity::packageName, col -> col.primaryKey().notNull());
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_VERSION = VULNERABILITY_FINDINGS.column("version", SqlTypes.STRING.configure(SqlParameter.length(128)), VulnerabilityFindingEntity::version, col -> col.primaryKey().notNull());
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_ID = VULNERABILITY_FINDINGS.column("vulnerability_id", SqlTypes.STRING.configure(SqlParameter.length(128)), VulnerabilityFindingEntity::vulnerabilityId, col -> col.primaryKey().notNull());
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_ALIASES = VULNERABILITY_FINDINGS.column("aliases", SqlTypes.TEXT, VulnerabilityFindingEntity::aliases, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_SUMMARY = VULNERABILITY_FINDINGS.column("summary", SqlTypes.TEXT, VulnerabilityFindingEntity::summary, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_SEVERITY = VULNERABILITY_FINDINGS.column("severity", SqlTypes.STRING.configure(SqlParameter.length(16)), VulnerabilityFindingEntity::severity, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, Long> FINDING_RANK = VULNERABILITY_FINDINGS.column("severity_rank", SqlTypes.LONG, VulnerabilityFindingEntity::rank, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, Double> FINDING_SCORE = VULNERABILITY_FINDINGS.column("score", SqlTypes.DOUBLE, VulnerabilityFindingEntity::score);
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_VECTOR = VULNERABILITY_FINDINGS.column("vector", SqlTypes.STRING.configure(SqlParameter.length(256)), VulnerabilityFindingEntity::vector);
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_AFFECTED = VULNERABILITY_FINDINGS.column("affected", SqlTypes.TEXT, VulnerabilityFindingEntity::affected, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_FIXED = VULNERABILITY_FINDINGS.column("fixed", SqlTypes.TEXT, VulnerabilityFindingEntity::fixed, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_REFERENCES = VULNERABILITY_FINDINGS.column("references_json", SqlTypes.TEXT, VulnerabilityFindingEntity::references, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, Instant> FINDING_FIRST_SEEN_AT = VULNERABILITY_FINDINGS.column("first_seen_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), VulnerabilityFindingEntity::firstSeenAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, Instant> FINDING_LAST_SEEN_AT = VULNERABILITY_FINDINGS.column("last_seen_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), VulnerabilityFindingEntity::lastSeenAt, SqlColumnBuilder::notNull);
	public static final SqlColumn<VulnerabilityFindingEntity, Instant> FINDING_RESOLVED_AT = VULNERABILITY_FINDINGS.column("resolved_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), VulnerabilityFindingEntity::resolvedAt);
	public static final SqlColumn<VulnerabilityFindingEntity, String> FINDING_COMPONENT = VULNERABILITY_FINDINGS.column("component", SqlTypes.TEXT, VulnerabilityFindingEntity::component);
	public static final SqlCompositePrimaryKey<VulnerabilityFindingEntity> FINDING_PK = VULNERABILITY_FINDINGS.compositePrimaryKey(FINDING_REPOSITORY, FINDING_PACKAGE, FINDING_VERSION, FINDING_ID);

	public static final SqlTable<BlobCatalogEntity> BLOB_CATALOGS = SqlTable.create(BlobCatalogEntity.class, "blob_catalogs");
	public static final SqlColumn<BlobCatalogEntity, String> CATALOG_SHA256 = BLOB_CATALOGS.column("sha256", SqlTypes.STRING.configure(SqlParameter.length(64)), BlobCatalogEntity::sha256, col -> col.primaryKey().notNull());
	public static final SqlColumn<BlobCatalogEntity, String> CATALOG_KIND = BLOB_CATALOGS.column("kind", SqlTypes.STRING.configure(SqlParameter.length(16)), BlobCatalogEntity::kind, col -> col.primaryKey().notNull());
	public static final SqlColumn<BlobCatalogEntity, Long> CATALOG_REVISION = BLOB_CATALOGS.column("revision", SqlTypes.LONG, BlobCatalogEntity::revision, SqlColumnBuilder::notNull);
	public static final SqlColumn<BlobCatalogEntity, String> CATALOG_DATA = BLOB_CATALOGS.column("data", SqlTypes.TEXT, BlobCatalogEntity::data, SqlColumnBuilder::notNull);
	public static final SqlColumn<BlobCatalogEntity, Instant> CATALOG_ANALYZED_AT = BLOB_CATALOGS.column("analyzed_at", SqlTypes.INSTANT.configure(SqlParameter.fractional(6)), BlobCatalogEntity::analyzedAt, SqlColumnBuilder::notNull);
	public static final SqlCompositePrimaryKey<BlobCatalogEntity> CATALOG_PK = BLOB_CATALOGS.compositePrimaryKey(CATALOG_SHA256, CATALOG_KIND);
	
	/**
	 * The tables of the initial schema, they are created if missing on startup.<br>
	 * Every later schema change (new tables, columns, indexes) is a migration in {@link Migrations}.<br>
	 */
	public static final List<SqlTable<?>> BASELINE = List.of(USERS, TOKENS, REPOSITORIES, PERMISSIONS, FILES, PACKAGE_VERSIONS, DIST_TAGS);
	
	private Tables() {}
}
