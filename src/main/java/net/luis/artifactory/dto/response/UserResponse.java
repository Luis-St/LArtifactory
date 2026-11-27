package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.UserEntity;
import net.luis.artifactory.database.entity.UserSecurityEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * @param email The verified email address, null if none is set
 * @param mfaEnabled Whether the user signs in with a second factor
 * @param groups The groups the user is a member of
 */
public record UserResponse(
	@NonNull String username,
	boolean admin,
	@NonNull Instant createdAt,
	@Nullable String email,
	boolean mfaEnabled,
	@NonNull List<String> groups
) {
	
	@NonNull
	public static UserResponse of(@NonNull UserEntity entity, @Nullable UserSecurityEntity security, @NonNull List<String> groups) {
		return new UserResponse(entity.username(), entity.admin(), entity.createdAt(), security == null ? null : security.email(), security != null && security.mfaEnabled(), groups);
	}
}
