package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;

/**
 * The ssh host key of a server, to be compared by the administrator before it is pinned.<br>
 *
 * @param type The type of the key, e.g. {@code ssh-ed25519}
 * @param fingerprint The SHA256 fingerprint, e.g. {@code SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8}
 */
public record HostKeyResponse(@NonNull String host, int port, @NonNull String type, @NonNull String fingerprint) {}
