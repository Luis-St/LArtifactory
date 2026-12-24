package net.luis.artifactory.auth;

import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.RepositoryType;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.function.Supplier;

/**
 * What a caller may do in one repository: a level on the whole repository and levels restricted to {@link AccessPattern patterns}.<br>
 * The levels are already capped by the level of the token or session of the caller, and a public repository grants
 * {@code READ} on everything to everyone.<br>
 */
public final class RepositoryAccess {

	private final RepositoryEntity repository;
	private final RepositoryType type;
	private final @Nullable Principal principal;
	private final @Nullable AccessLevel level;
	private final List<Restricted> restricted;

	RepositoryAccess(@NonNull RepositoryEntity repository, @Nullable Principal principal, @Nullable AccessLevel level, @NonNull List<Restricted> restricted) {
		this.repository = Objects.requireNonNull(repository, "Repository must not be null");
		this.type = Objects.requireNonNull(RepositoryType.byId(repository.type()), "Repository type must be known");
		this.principal = principal;
		AccessLevel effective = repository.publicRead() && level == null ? AccessLevel.READ : level;
		this.level = effective;
		// A pattern grant that does not exceed the level on the whole repository adds nothing
		this.restricted = restricted.stream().filter(grant -> effective == null || !effective.includes(grant.level())).toList();
	}

	private RepositoryAccess(@NonNull RepositoryEntity repository, @NonNull AccessPattern pattern) {
		this.repository = repository;
		this.type = Objects.requireNonNull(RepositoryType.byId(repository.type()), "Repository type must be known");
		this.principal = null;
		this.level = null;
		this.restricted = List.of(new Restricted(pattern, AccessLevel.READ));
	}

	/**
	 * Read access to nothing but what the pattern matches, even in a public repository, to select content the way a grant does.<br>
	 */
	@NonNull
	public static RepositoryAccess restrictedTo(@NonNull RepositoryEntity repository, @NonNull String pattern) {
		RepositoryType type = Objects.requireNonNull(RepositoryType.byId(repository.type()), "Repository type must be known");
		return new RepositoryAccess(repository, AccessPattern.compile(type, pattern));
	}

	@NonNull
	private static AccessLevel max(@Nullable AccessLevel first, @NonNull AccessLevel second) {
		return first == null || second.includes(first) ? second : first;
	}

	@NonNull
	private static String describe(@NonNull AccessLevel level) {
		return switch (level) {
			case READ -> "read";
			case WRITE -> "publish";
			case DELETE -> "delete";
		};
	}

	@NonNull
	public RepositoryEntity repository() {
		return this.repository;
	}

	@NonNull
	public RepositoryType type() {
		return this.type;
	}

	@Nullable
	public Principal principal() {
		return this.principal;
	}

	/**
	 * The level on the whole repository, null if the caller has none.<br>
	 */
	@Nullable
	public AccessLevel level() {
		return this.level;
	}

	/**
	 * The highest level the caller has anywhere in the repository, null if the caller has none.<br>
	 */
	@Nullable
	public AccessLevel maxLevel() {
		AccessLevel max = this.level;
		for (Restricted grant : this.restricted) {
			max = max(max, grant.level());
		}
		return max;
	}

	/**
	 * The patterns that grant more than the level on the whole repository, with their levels.<br>
	 */
	@NonNull
	public List<Restricted> restricted() {
		return this.restricted;
	}

	/**
	 * Whether the caller has the level on the whole repository.<br>
	 */
	public boolean allows(@NonNull AccessLevel required) {
		return this.level != null && this.level.includes(required);
	}

	/**
	 * Whether the caller has the level on at least a part of the repository.<br>
	 */
	public boolean allowsAny(@NonNull AccessLevel required) {
		AccessLevel max = this.maxLevel();
		return max != null && max.includes(required);
	}

	/**
	 * Whether the caller has the level on a part of the repository only, a list of its content then has to be filtered.<br>
	 */
	public boolean isRestricted(@NonNull AccessLevel required) {
		return !this.allows(required) && this.allowsAny(required);
	}

	/**
	 * Whether the caller has the level on the subject, a package name or for path based types a path.<br>
	 * A null subject (content that belongs to no package) is only covered by the level on the whole repository.<br>
	 */
	public boolean allows(@NonNull AccessLevel required, @Nullable String subject) {
		if (this.allows(required)) {
			return true;
		}
		if (subject == null) {
			return false;
		}
		for (Restricted grant : this.restricted) {
			if (grant.level().includes(required) && grant.pattern().matches(subject)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether the caller has the level on a file, its path for path based types and its package otherwise.<br>
	 */
	public boolean allowsFile(@NonNull AccessLevel required, @NonNull FileEntity file) {
		return this.allows(required, AccessPattern.pathBased(this.type) ? file.path() : file.packageName());
	}

	/**
	 * Whether the caller may have the level on a path below the folder of a path based repository.<br>
	 *
	 * @param folder The folder with a trailing slash, empty for the root
	 */
	public boolean allowsBelow(@NonNull AccessLevel required, @NonNull String folder) {
		if (this.allows(required)) {
			return true;
		}
		for (Restricted grant : this.restricted) {
			if (grant.level().includes(required) && grant.pattern().mayMatchBelow(folder)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Whether the caller has the level on a package.<br>
	 * A Maven package is covered if a pattern can match a file in its folder, its files are checked one by one.
	 * Generic repositories have no packages.<br>
	 */
	public boolean allowsPackage(@NonNull AccessLevel required, @NonNull String packageName) {
		return switch (this.type) {
			case MAVEN -> this.allowsBelow(required, AccessPattern.mavenFolder(packageName) + "/");
			case GENERIC -> this.allows(required);
			default -> this.allows(required, packageName);
		};
	}

	/**
	 * Whether the caller has the level on a version of a package, a Maven version is covered if a pattern can match a file in its folder.<br>
	 */
	public boolean allowsVersion(@NonNull AccessLevel required, @NonNull String packageName, @NonNull String version) {
		if (this.type == RepositoryType.MAVEN) {
			return this.allowsBelow(required, AccessPattern.mavenFolder(packageName) + "/" + version + "/");
		}
		return this.allowsPackage(required, packageName);
	}

	/**
	 * Requires the level on a subject that was found by a lookup, e.g. the package of a requested file.<br>
	 * A caller that may not even read the subject gets the error of a missing subject, so a denied lookup does not reveal what exists.<br>
	 *
	 * @throws RuntimeException The error of the supplier if the caller can not read the subject, {@code 403} if it lacks the level
	 */
	public void requireFound(@NonNull AccessLevel required, @Nullable String subject, @NonNull Supplier<? extends RuntimeException> notFound) {
		if (this.allows(required, subject)) {
			return;
		}
		if (!this.allows(AccessLevel.READ, subject)) {
			throw notFound.get();
		}
		throw this.forbidden(required, subject);
	}

	/**
	 * The error of a request the caller has no level for.<br>
	 */
	@NonNull
	public HttpError forbidden(@NonNull AccessLevel required, @Nullable String subject) {
		if (subject == null) {
			return HttpError.forbidden("Not permitted to " + describe(required) + " in repository " + this.repository.name());
		}
		return HttpError.forbidden("Not permitted to " + describe(required) + " " + subject + " in repository " + this.repository.name());
	}

	/**
	 * A level restricted to the subjects matching a pattern.<br>
	 */
	public record Restricted(@NonNull AccessPattern pattern, @NonNull AccessLevel level) {}
}
