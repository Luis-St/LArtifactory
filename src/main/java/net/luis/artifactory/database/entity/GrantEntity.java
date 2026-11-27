package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

/**
 * An access level granted to a user or a group on a repository, or on all repositories with {@code *}.<br>
 *
 * @param repository The name of the repository, {@code *} for all repositories
 * @param subjectType {@code user} or {@code group}
 * @param subject The name of the user or the group
 * @param pattern The packages or paths the grant is restricted to, empty for the whole repository
 * @param level The granted access level (READ, WRITE or DELETE)
 */
public record GrantEntity(
	@NonNull String repository,
	@NonNull String subjectType,
	@NonNull String subject,
	@NonNull String pattern,
	@NonNull String level
) {
	
	public static final String USER = "user";
	public static final String GROUP = "group";
}
