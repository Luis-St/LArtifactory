package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A group of users, permissions granted to a group apply to all of its members.<br>
 *
 * @param name The unique name of the group
 * @param description What the group is for, null if none is set
 * @param createdAt When the group was created
 */
public record GroupEntity(
	@NonNull String name,
	@Nullable String description,
	@NonNull Instant createdAt
) {}
