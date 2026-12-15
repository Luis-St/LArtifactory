package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;

import java.util.List;

/**
 * The archives of the backup directory.<br>
 *
 * @param directory The backup directory on the server, {@code ARTIFACTORY_BACKUP_PATH}
 * @param scheduledEncrypted Whether scheduled backups are encrypted with {@code ARTIFACTORY_BACKUP_PASSPHRASE}
 * @param archives The archives, the newest first
 */
public record BackupListResponse(@NonNull String directory, boolean scheduledEncrypted, @NonNull List<BackupResponse> archives) {}
