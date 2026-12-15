package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * What an export writes.<br>
 *
 * @param kind {@link BackupManifest#FULL} for the whole instance, {@link BackupManifest#REPOSITORIES} for the given repositories
 * @param repositories The repositories of an export of repositories
 * @param options The optional parts
 * @param passphrase The passphrase the archive is encrypted with, null for an archive that is not encrypted
 * @param confirmUnencrypted Whether a full backup is written without a passphrase, it carries every secret of the instance, so this has to be confirmed
 */
public record ExportRequest(@NonNull String kind, @NonNull List<String> repositories, @NonNull BackupOptions options, @Nullable String passphrase, boolean confirmUnencrypted) {

	public ExportRequest {
		Objects.requireNonNull(kind, "Kind must not be null");
		Objects.requireNonNull(options, "Options must not be null");
		repositories = List.copyOf(Objects.requireNonNullElse(repositories, List.of()));
	}

	public boolean full() {
		return BackupManifest.FULL.equals(this.kind);
	}
}
