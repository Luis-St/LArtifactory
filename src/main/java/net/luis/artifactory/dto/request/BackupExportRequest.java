package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Starts an export into the backup directory.<br>
 *
 * @param kind {@code full} (default) for the whole instance, {@code repositories} for the given repositories
 * @param repositories The repositories of an export of repositories
 * @param includeAudit Whether a full backup carries the audit log, true by default
 * @param includeStatistics Whether the download statistics are carried, true by default
 * @param includeCache Whether remote repositories carry their cached files and metadata, false by default
 * @param includeGrants Whether an export of repositories carries their grants, true by default, a full backup always carries all grants
 * @param passphrase Encrypts the archive with this passphrase (at least 12 characters), the archive is not encrypted without it
 * @param useServerPassphrase Encrypts the archive with {@code ARTIFACTORY_BACKUP_PASSPHRASE}, the passphrase of the scheduled backups, instead of passphrase
 * @param confirmUnencrypted Required for a full backup without passphrase, it carries the password pepper, the signing keys and the upstream passwords
 */
public record BackupExportRequest(
	@Nullable String kind,
	@Nullable List<String> repositories,
	@Nullable Boolean includeAudit,
	@Nullable Boolean includeStatistics,
	@Nullable Boolean includeCache,
	@Nullable Boolean includeGrants,
	@Nullable String passphrase,
	@Nullable Boolean useServerPassphrase,
	@Nullable Boolean confirmUnencrypted
) {}
