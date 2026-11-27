package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * The effective access of a user per repository and the grants it comes from.<br>
 *
 * @param admin Whether the user is an administrator, who has full access without grants
 * @param groups The groups the user is a member of
 * @param repositories The repositories the user can access, an administrator lists none
 */
public record UserAccessResponse(
	@NonNull String username,
	boolean admin,
	@NonNull List<String> groups,
	@NonNull List<RepositoryLevel> repositories
) {
	
	/**
	 * @param level The level on the whole repository, null if the user only has restricted levels
	 * @param publicRead Whether everyone can read the repository, which grants READ without a grant
	 * @param grants The grants that apply to the repository, those on {@code *} included
	 */
	public record RepositoryLevel(
		@NonNull String repository,
		@NonNull String type,
		@Nullable String level,
		boolean publicRead,
		@NonNull List<PermissionResponse> grants
	) {}
}
