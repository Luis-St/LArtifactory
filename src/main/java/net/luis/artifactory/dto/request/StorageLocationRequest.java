package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * A storage location to create, or the changes of one, omitted fields are kept on a change.<br>
 * The secrets are write only, an omitted or empty secret keeps the stored one.<br>
 *
 * @param name The unique name, lowercase letters, digits, dots, dashes and underscores
 * @param type The type, {@code local} or {@code sftp}, it can not be changed
 * @param state The state on a change, {@code active} or {@code read_only}
 * @param path The absolute directory of a local location, empty to follow {@code ARTIFACTORY_STORAGE_PATH}
 * @param host The server of an sftp location
 * @param port The ssh port of an sftp location, 22 if omitted, 23 for a Hetzner Storage Box
 * @param username The user of an sftp location
 * @param baseDirectory The directory of an sftp location relative to the directory the user starts in, empty for that directory
 * @param privateKeyPath An OpenSSH private key file on the server, it replaces an inline key
 * @param privateKey An OpenSSH private key given inline, stored in the database, it replaces a key file
 * @param passphrase The passphrase of the private key, a new key without a passphrase removes the stored one
 * @param password The password of the user, discouraged, a key is safer
 * @param clearPassword Removes the stored password on a change
 * @param clearPrivateKey Removes the stored private key (file or inline) and its passphrase on a change
 * @param hostKeyFingerprint The SHA256 fingerprint of the host key, see {@code POST /api/storage/locations/host-key}
 */
public record StorageLocationRequest(
	@Nullable String name,
	@Nullable String type,
	@Nullable String state,
	@Nullable String path,
	@Nullable String host,
	@Nullable Integer port,
	@Nullable String username,
	@Nullable String baseDirectory,
	@Nullable String privateKeyPath,
	@Nullable String privateKey,
	@Nullable String passphrase,
	@Nullable String password,
	@Nullable Boolean clearPassword,
	@Nullable Boolean clearPrivateKey,
	@Nullable String hostKeyFingerprint
) {}
