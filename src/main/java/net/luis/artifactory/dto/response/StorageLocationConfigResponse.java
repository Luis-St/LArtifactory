package net.luis.artifactory.dto.response;

import net.luis.artifactory.storage.LocalLocationConfig;
import net.luis.artifactory.storage.LocationConfig;
import net.luis.artifactory.storage.SftpLocationConfig;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;

/**
 * The configuration of a storage location without its secrets, only whether they are configured.<br>
 * The fields of the other type are null.<br>
 *
 * @param path The configured directory of a local location, null if it follows {@code ARTIFACTORY_STORAGE_PATH}
 * @param effectivePath The directory a local location stores to
 * @param followsStoragePath Whether a local location follows {@code ARTIFACTORY_STORAGE_PATH}
 * @param error Why the stored configuration is not valid, null if it is
 */
public record StorageLocationConfigResponse(
	@Nullable String path,
	@Nullable String effectivePath,
	@Nullable Boolean followsStoragePath,
	@Nullable String host,
	@Nullable Integer port,
	@Nullable String username,
	@Nullable String baseDirectory,
	@Nullable String privateKeyPath,
	@Nullable Boolean privateKeyConfigured,
	@Nullable Boolean passphraseConfigured,
	@Nullable Boolean passwordConfigured,
	@Nullable String hostKeyFingerprint,
	@Nullable String error
) {
	
	@NonNull
	public static StorageLocationConfigResponse of(@NonNull LocationConfig config, @Nullable Path effectivePath) {
		return switch (config) {
			case LocalLocationConfig local -> new StorageLocationConfigResponse(local.path() == null ? null : local.path().toString(), effectivePath == null ? null : effectivePath.toString(),
				local.path() == null, null, null, null, null, null, null, null, null, null, null);
			case SftpLocationConfig sftp -> new StorageLocationConfigResponse(null, null, null, sftp.host(), sftp.port(), sftp.username(), sftp.baseDirectory(), sftp.privateKeyPath(),
				sftp.hasPrivateKey(), sftp.passphrase() != null, sftp.password() != null, sftp.hostKeyFingerprint(), null);
		};
	}
	
	@NonNull
	public static StorageLocationConfigResponse invalid(@NonNull String error) {
		return new StorageLocationConfigResponse(null, null, null, null, null, null, null, null, null, null, null, null, error);
	}
}
