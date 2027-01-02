package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.RemoteConfigEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.repository.MutableTags;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

public record RepositoryResponse(
	@NonNull String id,
	@NonNull String name,
	@NonNull String type,
	@Nullable String description,
	boolean publicRead,
	boolean allowRedeploy,
	@NonNull List<String> mutableTags,
	@NonNull Instant createdAt,
	@NonNull String url,
	@NonNull String kind,
	@Nullable RemoteInfo remote,
	@NonNull List<String> members,
	@Nullable String access,
	boolean restricted,
	@Nullable Long maxSize
) {
	
	/**
	 * @param id The unique id, the name is only unique among the repositories of the same type
	 * @param access The highest access level of the caller (READ, WRITE or DELETE), null for an anonymous reader of a public repository
	 * @param restricted Whether the access level only applies to the packages or paths of patterns of the grants of the caller
	 * @param maxSize The storage quota in bytes, null for no limit
	 * @param mutableTags The tag patterns of an OCI repository whose tags can be moved although the repository does not allow redeploys
	 */
	@NonNull
	public static RepositoryResponse of(@NonNull RepositoryEntity entity, @NonNull String url, @NonNull String kind, @Nullable RemoteInfo remote, @NonNull List<String> members, @Nullable String access, boolean restricted, @Nullable Long maxSize) {
		return new RepositoryResponse(entity.id(), entity.name(), entity.type(), entity.description(), entity.publicRead(), entity.allowRedeploy(), MutableTags.parse(entity.mutableTags()).patterns(), entity.createdAt(), url, kind, remote, members, access, restricted, maxSize);
	}
	
	/**
	 * Upstream info of a remote repository, the password is never exposed.<br>
	 *
	 * @param upstreamKey The public key the upstream of a Debian repository is verified with, it is public and returned as stored
	 */
	public record RemoteInfo(
		@NonNull String url,
		boolean cacheEnabled,
		@Nullable String username,
		boolean hasPassword,
		@Nullable String upstreamKey
	) {
		
		@NonNull
		public static RemoteInfo of(@NonNull RemoteConfigEntity entity) {
			return new RemoteInfo(entity.url(), entity.cacheEnabled(), entity.username(), entity.password() != null && !entity.password().isEmpty(), entity.upstreamKey());
		}
	}
}
