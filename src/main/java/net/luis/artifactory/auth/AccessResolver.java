package net.luis.artifactory.auth;

import net.luis.artifactory.database.entity.GrantEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.repository.RepositoryType;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * Computes the {@link RepositoryAccess access} of one caller from its grants, which are loaded once for all repositories of a request.<br>
 * <p>
 *     The level of a caller is the highest level of the grants of the user and of its groups that apply to the repository,
 *     grants on {@code *} apply to every repository. Administrators have every level without grants.
 *     A token or a token session caps every level at its own level, so a restricted grant is capped the same way as a grant on the whole repository.
 * </p>
 */
public final class AccessResolver {

	private final @Nullable Principal principal;
	private final List<GrantEntity> grants;

	AccessResolver(@Nullable Principal principal, @NonNull List<GrantEntity> grants) {
		this.principal = principal;
		this.grants = List.copyOf(grants);
	}

	@NonNull
	private static AccessLevel max(@Nullable AccessLevel first, @NonNull AccessLevel second) {
		return first == null || second.includes(first) ? second : first;
	}

	@Nullable
	public Principal principal() {
		return this.principal;
	}

	@NonNull
	public RepositoryAccess access(@NonNull RepositoryEntity repository) {
		if (this.principal == null) {
			return new RepositoryAccess(repository, null, null, List.of());
		}
		AccessLevel cap = this.principal.tokenLevel();
		if (this.principal.admin()) {
			return new RepositoryAccess(repository, this.principal, cap == null ? AccessLevel.DELETE : cap, List.of());
		}
		RepositoryType type = Objects.requireNonNull(RepositoryType.byId(repository.type()), "Repository type must be known");
		AccessLevel whole = null;
		List<RepositoryAccess.Restricted> restricted = new ArrayList<>();
		for (GrantEntity grant : this.grants) {
			AccessLevel level = AccessLevel.parse(grant.level());
			if (level == null || (!grant.repository().equals(repository.name()) && !"*".equals(grant.repository()))) {
				continue;
			}
			if (cap != null) {
				level = AccessLevel.min(level, cap);
			}
			if (grant.pattern().isEmpty()) {
				whole = max(whole, level);
			} else {
				restricted.add(new RepositoryAccess.Restricted(AccessPattern.compile(type, grant.pattern()), level));
			}
		}
		return new RepositoryAccess(repository, this.principal, whole, restricted);
	}
}
