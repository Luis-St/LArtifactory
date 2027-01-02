package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A repository.<br>
 *
 * @param id Unique id, everything that belongs to the repository is stored under it
 * @param name The name clients use in urls, only unique among the repositories of the same type
 * @param type The id of the {@link net.luis.artifactory.repository.RepositoryType type}
 */
public record RepositoryEntity(
	@NonNull String id,
	@NonNull String name,
	@NonNull String type,
	@Nullable String description,
	boolean publicRead,
	boolean allowRedeploy,
	@NonNull Instant createdAt,
	@Nullable String mutableTags
) {
	
	/**
	 * The unique readable form of the repository, {@code type/name}, which is how the api, the audit log and the configuration refer to it.<br>
	 */
	@NonNull
	public static String reference(@NonNull String type, @NonNull String name) {
		return type + "/" + name;
	}
	
	/**
	 * Whether a filter of a request means the repository, with its {@link #reference() reference} or only its name, which several repositories can share.<br>
	 */
	public boolean isReferredBy(@NonNull String filter) {
		return filter.equals(this.name) || filter.equals(this.reference());
	}
	
	@NonNull
	public String reference() {
		return reference(this.type, this.name);
	}
}
