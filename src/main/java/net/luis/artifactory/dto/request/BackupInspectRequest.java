package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * Reads the manifest of an encrypted archive.<br>
 *
 * @param passphrase The passphrase of the archive
 */
public record BackupInspectRequest(@Nullable String passphrase) {}
