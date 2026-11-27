package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.GroupEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * @param members The user names of the members, sorted
 */
public record GroupResponse(
	@NonNull String name,
	@Nullable String description,
	@NonNull Instant createdAt,
	@NonNull List<String> members
) {
	
	@NonNull
	public static GroupResponse of(@NonNull GroupEntity entity, @NonNull List<String> members) {
		return new GroupResponse(entity.name(), entity.description(), entity.createdAt(), members);
	}
}
