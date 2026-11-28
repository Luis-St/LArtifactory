package net.luis.artifactory.handler.format;

import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.repository.RepositoryClass;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * A copy or move of package versions, or of a path of a generic repository, from one repository into a local repository of the same type.<br>
 *
 * @param source The access of the caller to the source repository, a local or a remote repository
 * @param sourceKind The class of the source repository, versions are only moved out of a local repository
 * @param target The access of the caller to the target repository, a local repository
 * @param packageName The package, null for a generic repository
 * @param versions The versions of the package, empty for a generic repository
 * @param path The file or folder of a generic repository, null for the other types
 * @param targetPath The path the file or folder gets in the target, null for the path of the source
 * @param move Whether the versions are deleted from the source once they were copied
 * @param distribution The distribution of the copied Debian packages, null to keep the distribution of their pool path
 * @param component The component of the copied Debian packages, null to keep their component
 */
public record Promotion(@NonNull RepositoryAccess source, @NonNull RepositoryClass sourceKind, @NonNull RepositoryAccess target, @Nullable String packageName, @NonNull List<String> versions,
						@Nullable String path, @Nullable String targetPath, boolean move, @Nullable String distribution, @Nullable String component) {

	public Promotion {
		Objects.requireNonNull(source, "Source must not be null");
		Objects.requireNonNull(sourceKind, "Source kind must not be null");
		Objects.requireNonNull(target, "Target must not be null");
		versions = List.copyOf(versions);
	}

	/**
	 * The user that promotes, the creator of the copied files and versions.<br>
	 */
	@Nullable
	public String username() {
		return this.target.principal() == null ? null : this.target.principal().username();
	}

	/**
	 * What a promotion copied.<br>
	 *
	 * @param versions The promoted versions, a generic repository has none
	 * @param files The number of promoted files
	 * @param changed Whether something was copied or moved, false if the target already had the identical files
	 */
	public record Result(@NonNull List<String> versions, int files, boolean changed) {}
}
