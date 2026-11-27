package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * @param name The unique name of the group
 * @param description What the group is for
 * @param members The initial members
 */
public record CreateGroupRequest(
	@Nullable String name,
	@Nullable String description,
	@Nullable List<String> members
) {}
