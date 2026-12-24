package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * A table a backup carries, with the column that names its repository and what decides whether its rows are part of a backup.<br>
 * <p>
 *     The tables are listed in {@link #ALL} in the order they are restored, the tables a backup leaves out are listed in {@link #DERIVED}.
 *     Only the names listed here are read from an archive, so an archive can not name another table or a column that is not one of the table.
 * </p>
 *
 * @param name The name of the table
 * @param repositoryColumn The column with the name of the repository a row belongs to, null for a table of the instance
 * @param instance Whether the table is only part of a full backup, e.g. the users, even if it has a repository column like the scoped webhooks
 * @param content Whether the rows are content of the repository, which a remote repository only carries with its cached content
 * @param part The option that adds the table to a backup, null if it is always part of it
 */
public record BackupTable(@NonNull String name, @Nullable String repositoryColumn, boolean instance, boolean content, @Nullable Part part) {

	/**
	 * The grants of the repositories, an import only grants the users and groups the administrator confirms.<br>
	 */
	public static final BackupTable ACCESS_GRANTS = configuration("access_grants", "repository", Part.GRANTS);
	/**
	 * The tables of a backup in the order of a restore.<br>
	 */
	public static final List<BackupTable> ALL = List.of(
		instance("users"),
		instance("user_security"),
		instance("mail_notifications"),
		instance("tokens"),
		instance("token_meta"),
		instance("user_groups"),
		instance("group_members"),
		instance("instance_settings"),
		configuration("repositories", "name", null),
		configuration("repository_kinds", "repository", null),
		configuration("remote_repositories", "repository", null),
		configuration("virtual_members", "repository", null),
		configuration("repository_settings", "repository", null),
		ACCESS_GRANTS,
		configuration("trusted_keys", "repository", null),
		new BackupTable("webhooks", "repository", true, false, null),
		content("package_versions", null),
		content("dist_tags", null),
		content("files", null),
		content("package_documents", null),
		content("generated_signatures", null),
		content("download_stats", Part.STATISTICS),
		new BackupTable("remote_metadata", "repository", false, false, Part.CACHE),
		new BackupTable("audit_log", null, true, false, Part.AUDIT)
	);
	/**
	 * The tables a backup leaves out, a full restore empties them: sessions and webhook deliveries are state of the running instance,
	 * the signature, integrity and vulnerability results are computed again from the restored files, the permissions are the rows of the old permission model.<br>
	 * The job runs, the checks of blobs, the packages found in blobs and the cached OSV advisories are kept, they belong to the server and its storage and not to the restored instance.<br>
	 */
	public static final List<String> DERIVED = List.of("sessions", "webhook_deliveries", "signature_checks", "integrity_problems", "vulnerability_scans", "vulnerability_findings", "permissions");

	public BackupTable {
		Objects.requireNonNull(name, "Name must not be null");
	}

	@NonNull
	private static BackupTable instance(@NonNull String name) {
		return new BackupTable(name, null, true, false, null);
	}

	@NonNull
	private static BackupTable configuration(@NonNull String name, @NonNull String repositoryColumn, @Nullable Part part) {
		return new BackupTable(name, repositoryColumn, false, false, part);
	}

	@NonNull
	private static BackupTable content(@NonNull String name, @Nullable Part part) {
		return new BackupTable(name, "repository", false, true, part);
	}

	@NonNull
	public static Optional<BackupTable> byName(@NonNull String name) {
		return ALL.stream().filter(table -> table.name.equals(name)).findFirst();
	}

	/**
	 * Whether the table is part of a backup of the kind with the options.<br>
	 */
	public boolean includedIn(boolean full, @NonNull BackupOptions options) {
		if (this.instance && !full) {
			return false;
		}
		if (this.part == null) {
			return true;
		}
		return switch (this.part) {
			case GRANTS -> full || options.includeGrants();
			case STATISTICS -> options.includeStatistics();
			case CACHE -> options.includeCache();
			case AUDIT -> options.includeAudit();
		};
	}

	/**
	 * The optional parts of a backup.<br>
	 */
	public enum Part {
		GRANTS, STATISTICS, CACHE, AUDIT
	}
}
