package net.luis.artifactory.dto.response;

import net.luis.artifactory.signing.FileSignature;
import org.jspecify.annotations.NonNull;

import java.util.List;

/**
 * The signature status of the files of a version.<br>
 *
 * @param policy The signature policy of the repository, {@code off}, {@code verify} or {@code require}
 * @param signs Whether the repository serves signatures of the server for artifacts uploaded without one
 * @param files The status of each signed file, the artifacts of Maven, the distributions of PyPI or the manifest of an OCI image
 */
public record SignaturesResponse(@NonNull String policy, boolean signs, @NonNull List<FileSignature> files) {}
