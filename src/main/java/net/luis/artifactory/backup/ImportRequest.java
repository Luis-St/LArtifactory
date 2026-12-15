package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * How an archive is imported.<br>
 *
 * @param mode {@link BackupManifest#FULL} restores the whole instance from a full backup, {@link BackupManifest#REPOSITORIES} imports repositories of any archive
 * @param repositories The repositories of the archive to import, empty for all of them
 * @param conflict {@link #SKIP}, {@link #RENAME} or {@link #REPLACE}, what happens to a repository whose name exists on this server
 * @param includeGrants Whether the grants of the imported repositories are imported, grants of users or groups that do not exist are skipped
 * @param grantSubjects The users and groups whose grants are imported, {@code user:<name>} or {@code group:<name>}, the grants of others are skipped,
 *                      because a user or group of another server is matched by name only and may be someone else here
 * @param confirm Whether a full restore may replace an instance that is not empty
 * @param passphrase The passphrase of an encrypted archive, it is only used for this import and never stored
 */
public record ImportRequest(@NonNull String mode, @NonNull List<String> repositories, @NonNull String conflict, boolean includeGrants, @NonNull List<String> grantSubjects, boolean confirm,
							@Nullable String passphrase) {

	public static final String SKIP = "skip";
	/**
	 * Imports the repository with the suffix {@link #RENAME_SUFFIX}, and a number if that name exists as well.<br>
	 */
	public static final String RENAME = "rename";
	/**
	 * Deletes the existing repository with its content and imports the one of the archive, only if both have the same type and class.<br>
	 */
	public static final String REPLACE = "replace";
	public static final List<String> CONFLICTS = List.of(SKIP, RENAME, REPLACE);
	public static final String RENAME_SUFFIX = "-imported";

	public ImportRequest {
		Objects.requireNonNull(mode, "Mode must not be null");
		Objects.requireNonNull(conflict, "Conflict must not be null");
		repositories = List.copyOf(Objects.requireNonNullElse(repositories, List.of()));
		grantSubjects = List.copyOf(Objects.requireNonNullElse(grantSubjects, List.of()));
	}
}
