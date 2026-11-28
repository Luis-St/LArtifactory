package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * The result of an upload of the web ui.<br>
 *
 * @param repository The repository the files were uploaded to
 * @param packageName The package the upload published, null for a generic repository
 * @param version The version the upload published, a digest for an OCI image, null for a generic repository
 * @param paths The paths of the stored files
 * @param created Whether something was stored, false if the identical files were already stored
 */
public record UploadResponse(
	@NonNull String repository,
	@Nullable String packageName,
	@Nullable String version,
	@NonNull List<String> paths,
	boolean created
) {}
