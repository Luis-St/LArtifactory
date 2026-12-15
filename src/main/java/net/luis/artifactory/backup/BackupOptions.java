package net.luis.artifactory.backup;

/**
 * The optional parts of a backup.<br>
 *
 * @param includeAudit Whether a full backup carries the audit log, it can be large and is not needed to run the instance
 * @param includeStatistics Whether the download statistics are carried
 * @param includeCache Whether remote repositories carry their cached files and metadata, they can be fetched from the upstream again
 * @param includeGrants Whether a backup of repositories carries the grants of these repositories, a full backup always carries all grants
 */
public record BackupOptions(boolean includeAudit, boolean includeStatistics, boolean includeCache, boolean includeGrants) {

	public static final BackupOptions DEFAULT = new BackupOptions(true, true, false, true);
}
