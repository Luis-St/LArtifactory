package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * The result of a promotion.<br>
 *
 * @param source The repository the versions were promoted from
 * @param target The repository the versions were promoted into
 * @param mode {@code copy} or {@code move}
 * @param packageName The package, null for a generic repository
 * @param versions The promoted versions, empty for a generic repository
 * @param path The promoted file or folder of a generic repository, null for the other types
 * @param targetPath The path of the file or folder in the target, null for the other types
 * @param files The number of promoted files, including those the target already had
 * @param changed Whether the target changed, false if it already had the identical files
 */
public record PromoteResponse(
	@NonNull String source,
	@NonNull String target,
	@NonNull String mode,
	@Nullable String packageName,
	@NonNull List<String> versions,
	@Nullable String path,
	@Nullable String targetPath,
	int files,
	boolean changed
) {}
