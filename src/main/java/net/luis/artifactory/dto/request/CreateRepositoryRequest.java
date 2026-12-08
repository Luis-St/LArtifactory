package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

import java.util.List;

public record CreateRepositoryRequest(
	@Nullable String name,
	@Nullable String type,
	@Nullable String description,
	@Nullable Boolean publicRead,
	@Nullable Boolean allowRedeploy,
	@Nullable List<String> mutableTags,
	@Nullable Remote remote,
	@Nullable List<String> members
) {
	
	/**
	 * Upstream configuration of a remote (proxy) repository.<br>
	 *
	 * @param upstreamKey The armored OpenPGP public key the upstream signs its {@code Release} with, Debian only, an empty key removes it
	 */
	public record Remote(
		@Nullable String url,
		@Nullable Boolean cacheEnabled,
		@Nullable String username,
		@Nullable String password,
		@Nullable String upstreamKey
	) {}
}
