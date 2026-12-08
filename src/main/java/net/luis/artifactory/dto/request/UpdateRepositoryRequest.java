package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

import java.util.List;

public record UpdateRepositoryRequest(
	@Nullable String description,
	@Nullable Boolean publicRead,
	@Nullable Boolean allowRedeploy,
	@Nullable List<String> mutableTags,
	CreateRepositoryRequest.@Nullable Remote remote,
	@Nullable List<String> members
) {}
