package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Copies or moves package versions, or a file or folder of a generic repository, into a local repository of the same type.<br>
 *
 * @param target The local repository the versions are promoted into
 * @param mode {@code copy} (default) or {@code move}, a move deletes the versions from the source once they were copied
 * @param packageName The package, not used for a generic repository
 * @param version One version of the package
 * @param versions Several versions of the package, promoted in one transaction
 * @param path The file or folder of a generic repository
 * @param targetPath The path the file or folder gets in the target, the path of the source by default
 * @param distribution The distribution of the promoted Debian packages, the distribution of the source by default and required for a remote source
 * @param component The component of the promoted Debian packages, the component of the source by default
 */
public record PromoteRequest(
	@Nullable String target,
	@Nullable String mode,
	@Nullable String packageName,
	@Nullable String version,
	@Nullable List<String> versions,
	@Nullable String path,
	@Nullable String targetPath,
	@Nullable String distribution,
	@Nullable String component
) {}
