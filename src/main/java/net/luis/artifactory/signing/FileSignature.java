package net.luis.artifactory.signing;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

/**
 * The signature status of one file of a version, as the version page shows it.<br>
 *
 * @param path The path of the file, the digest of an OCI manifest
 * @param check The verification result of the uploaded signatures, null if the repository does not verify signatures
 * @param serverSigned Whether the server serves a signature of its own for the file, because the repository signs artifacts and the file was uploaded without one
 */
public record FileSignature(@NonNull String path, @Nullable SignatureCheck check, boolean serverSigned) {}
