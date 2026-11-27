package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

/**
 * The membership of a user in a group.<br>
 *
 * @param group The name of the group
 * @param username The name of the member
 */
public record GroupMemberEntity(
	@NonNull String group,
	@NonNull String username
) {}
