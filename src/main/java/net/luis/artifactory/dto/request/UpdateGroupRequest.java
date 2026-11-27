package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * @param name The new name of the group, the members and permissions move with it
 * @param description The new description, empty removes it
 */
public record UpdateGroupRequest(
	@Nullable String name,
	@Nullable String description
) {}
