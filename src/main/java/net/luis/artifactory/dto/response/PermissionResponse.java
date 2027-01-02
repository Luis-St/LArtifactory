package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.GrantEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

/**
 * A grant of a user or a group, exactly one of both is set.<br>
 *
 * @param repository The repository as {@code type/name}, {@code *} for all repositories
 * @param pattern The packages or paths the grant is restricted to, null for the whole repository
 */
public record PermissionResponse(
	@NonNull String repository,
	@Nullable String username,
	@Nullable String group,
	@Nullable String pattern,
	@NonNull String level
) {
	
	@NonNull
	public static PermissionResponse of(@NonNull GrantEntity grant, @NonNull String repository) {
		boolean group = GrantEntity.GROUP.equals(grant.subjectType());
		return new PermissionResponse(repository, group ? null : grant.subject(), group ? grant.subject() : null, grant.pattern().isEmpty() ? null : grant.pattern(), grant.level());
	}
}
