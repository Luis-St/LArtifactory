package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * A grant of a user or a group, exactly one of both is set.<br>
 *
 * @param repository The repository, {@code *} for all repositories
 * @param username The user that is granted the level
 * @param group The group that is granted the level
 * @param pattern The packages or paths the grant is restricted to, empty or missing for the whole repository
 * @param level READ, WRITE or DELETE
 */
public record PermissionRequest(
	@Nullable String repository,
	@Nullable String username,
	@Nullable String group,
	@Nullable String pattern,
	@Nullable String level
) {}
