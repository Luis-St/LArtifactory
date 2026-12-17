package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * The passphrase of an archive to inspect or verify.<br>
 *
 * @param passphrase The passphrase of the archive
 * @param useServerPassphrase Decrypts the archive with {@code ARTIFACTORY_BACKUP_PASSPHRASE}, the passphrase of the scheduled backups, instead of passphrase
 */
public record BackupInspectRequest(@Nullable String passphrase, @Nullable Boolean useServerPassphrase) {}
