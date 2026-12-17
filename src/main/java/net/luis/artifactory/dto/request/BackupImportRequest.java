package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Starts an import of an archive of the backup directory.<br>
 *
 * @param mode {@code full} restores the whole instance from a full backup, {@code repositories} (default) imports repositories of any archive
 * @param repositories The repositories of the archive to import, all of them if empty
 * @param conflict {@code skip} (default), {@code rename} or {@code replace}, what happens to a repository whose name exists
 * @param includeGrants Whether the grants of the imported repositories are imported, true by default
 * @param grantSubjects The users and groups whose grants are imported, {@code user:<name>} or {@code group:<name>} as the manifest of the archive lists them in grantSubjects,
 *                      grants of others are skipped, a name of another server may be someone else here
 * @param confirm Required for a full restore of an instance that holds more than its initial administrator, the restore replaces everything
 * @param passphrase The passphrase of an encrypted archive
 * @param useServerPassphrase Decrypts the archive with {@code ARTIFACTORY_BACKUP_PASSPHRASE}, the passphrase of the scheduled backups, instead of passphrase
 */
public record BackupImportRequest(
	@Nullable String mode,
	@Nullable List<String> repositories,
	@Nullable String conflict,
	@Nullable Boolean includeGrants,
	@Nullable List<String> grantSubjects,
	@Nullable Boolean confirm,
	@Nullable String passphrase,
	@Nullable Boolean useServerPassphrase
) {}
