package net.luis.artifactory;

import net.luis.artifactory.auth.*;
import net.luis.artifactory.backup.BackupService;
import net.luis.artifactory.config.ServerConfig;
import net.luis.artifactory.http.BodyReader;
import net.luis.artifactory.integrity.IntegrityService;
import net.luis.artifactory.notification.NotificationService;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.scheduler.JobScheduler;
import net.luis.artifactory.settings.RepositorySettingsService;
import net.luis.artifactory.settings.SettingsService;
import net.luis.artifactory.storage.StorageMigrationService;
import net.luis.artifactory.storage.StorageService;
import net.luis.artifactory.storage.StorageSweepService;
import net.luis.artifactory.signing.SignatureService;
import net.luis.artifactory.vulnerability.VulnerabilityService;
import net.luis.utils.io.database.SqlDatabase;
import org.jspecify.annotations.NonNull;

import java.util.Objects;

public record Services(
	@NonNull ServerConfig config,
	@NonNull UserService users,
	@NonNull GroupService groups,
	@NonNull PermissionService permissions,
	@NonNull AuthService auth,
	@NonNull AccountSecurityService security,
	@NonNull TokenUsageService tokenUsage,
	@NonNull RepositoryService repositories,
	@NonNull ArtifactService artifacts,
	@NonNull PackageService packages,
	@NonNull BodyReader bodies,
	@NonNull AuditService audit,
	@NonNull WebhookService webhooks,
	@NonNull NotificationService notifications,
	@NonNull ProxyService proxy,
	@NonNull SettingsService settings,
	@NonNull RepositorySettingsService repositorySettings,
	@NonNull JobScheduler scheduler,
	@NonNull DownloadStatisticsService downloads,
	@NonNull DocumentService documents,
	@NonNull StorageService storage,
	@NonNull StorageMigrationService storageMigrations,
	@NonNull StorageSweepService storageSweeps,
	@NonNull SigningKeys signingKeys,
	@NonNull SignatureService signatures,
	@NonNull IntegrityService integrity,
	@NonNull VulnerabilityService vulnerabilities,
	@NonNull BackupService backups,
	@NonNull SqlDatabase database
) {
	
	public Services {
		Objects.requireNonNull(config, "Config must not be null");
		Objects.requireNonNull(users, "User service must not be null");
		Objects.requireNonNull(groups, "Group service must not be null");
		Objects.requireNonNull(permissions, "Permission service must not be null");
		Objects.requireNonNull(auth, "Auth service must not be null");
		Objects.requireNonNull(security, "Account security service must not be null");
		Objects.requireNonNull(tokenUsage, "Token usage service must not be null");
		Objects.requireNonNull(repositories, "Repository service must not be null");
		Objects.requireNonNull(artifacts, "Artifact service must not be null");
		Objects.requireNonNull(packages, "Package service must not be null");
		Objects.requireNonNull(bodies, "Body reader must not be null");
		Objects.requireNonNull(audit, "Audit service must not be null");
		Objects.requireNonNull(webhooks, "Webhook service must not be null");
		Objects.requireNonNull(notifications, "Notification service must not be null");
		Objects.requireNonNull(proxy, "Proxy service must not be null");
		Objects.requireNonNull(settings, "Settings service must not be null");
		Objects.requireNonNull(repositorySettings, "Repository settings service must not be null");
		Objects.requireNonNull(scheduler, "Job scheduler must not be null");
		Objects.requireNonNull(downloads, "Download statistics service must not be null");
		Objects.requireNonNull(documents, "Document service must not be null");
		Objects.requireNonNull(storage, "Storage service must not be null");
		Objects.requireNonNull(storageMigrations, "Storage migration service must not be null");
		Objects.requireNonNull(storageSweeps, "Storage sweep service must not be null");
		Objects.requireNonNull(signingKeys, "Signing keys must not be null");
		Objects.requireNonNull(signatures, "Signature service must not be null");
		Objects.requireNonNull(integrity, "Integrity service must not be null");
		Objects.requireNonNull(vulnerabilities, "Vulnerability service must not be null");
		Objects.requireNonNull(backups, "Backup service must not be null");
		Objects.requireNonNull(database, "Database must not be null");
	}
}
