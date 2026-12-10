package net.luis.artifactory.settings;

import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * The repositories a repository setting applies to, by their class and their type.<br>
 * A setting outside the scope of a repository is neither listed nor accepted for it, e.g. the settings of the cleanup of untagged OCI manifests
 * only appear for local OCI repositories, because the setting would have no effect anywhere else.<br>
 *
 * @param classes The classes of the repositories, at least one
 * @param types The types of the repositories, at least one
 */
public record RepositoryScope(@NonNull Set<RepositoryClass> classes, @NonNull Set<RepositoryType> types) {

	/**
	 * Every repository.<br>
	 */
	public static final RepositoryScope ALL = new RepositoryScope(EnumSet.allOf(RepositoryClass.class), EnumSet.allOf(RepositoryType.class));

	public RepositoryScope {
		Objects.requireNonNull(classes, "Classes must not be null");
		Objects.requireNonNull(types, "Types must not be null");
		if (classes.isEmpty() || types.isEmpty()) {
			throw new IllegalArgumentException("A repository scope needs at least one class and one type");
		}
		classes = Collections.unmodifiableSet(EnumSet.copyOf(classes));
		types = Collections.unmodifiableSet(EnumSet.copyOf(types));
	}

	/**
	 * The repositories of the given classes and every type.<br>
	 */
	@NonNull
	public static RepositoryScope of(@NonNull RepositoryClass first, @NonNull RepositoryClass @NonNull ... more) {
		return new RepositoryScope(EnumSet.of(first, more), EnumSet.allOf(RepositoryType.class));
	}

	/**
	 * Narrows the scope to the given types.<br>
	 *
	 * @throws IllegalArgumentException If none of the types is in the scope
	 */
	@NonNull
	public RepositoryScope types(@NonNull RepositoryType first, @NonNull RepositoryType @NonNull ... more) {
		Set<RepositoryType> narrowed = EnumSet.of(first, more);
		narrowed.retainAll(this.types);
		return new RepositoryScope(this.classes, narrowed);
	}

	/**
	 * Removes the given types from the scope.<br>
	 *
	 * @throws IllegalArgumentException If no type would be left
	 */
	@NonNull
	public RepositoryScope excludingTypes(@NonNull RepositoryType first, @NonNull RepositoryType @NonNull ... more) {
		Set<RepositoryType> narrowed = EnumSet.copyOf(this.types);
		narrowed.removeAll(EnumSet.of(first, more));
		return new RepositoryScope(this.classes, narrowed);
	}

	/**
	 * The repositories in both scopes.<br>
	 *
	 * @throws IllegalArgumentException If the scopes have no class or no type in common
	 */
	@NonNull
	public RepositoryScope intersect(@NonNull RepositoryScope other) {
		Objects.requireNonNull(other, "Other scope must not be null");
		Set<RepositoryClass> classes = EnumSet.copyOf(this.classes);
		classes.retainAll(other.classes);
		Set<RepositoryType> types = EnumSet.copyOf(this.types);
		types.retainAll(other.types);
		return new RepositoryScope(classes, types);
	}

	/**
	 * Whether a repository is in the scope.<br>
	 *
	 * @param type The type of the repository, null for an unknown type, which only a scope of every type includes
	 */
	public boolean includes(@Nullable RepositoryType type, @NonNull RepositoryClass kind) {
		return this.classes.contains(kind) && (type == null ? this.types.size() == RepositoryType.values().length : this.types.contains(type));
	}

	/**
	 * Describes the scope for an error message, e.g. {@code local oci repositories}.<br>
	 */
	@NonNull
	public String describe() {
		String classes = this.classes.size() == RepositoryClass.values().length ? "" : String.join(" or ", this.classes.stream().map(kind -> kind.name().toLowerCase(Locale.ROOT)).toList()) + " ";
		String types = this.types.size() == RepositoryType.values().length ? "" : String.join(", ", this.types.stream().map(RepositoryType::id).toList()) + " ";
		return classes + types + "repositories";
	}
}
