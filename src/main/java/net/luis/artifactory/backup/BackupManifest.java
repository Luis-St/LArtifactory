package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The first entry of an archive, {@code manifest.json}, which says what the archive holds and which server wrote it.<br>
 *
 * @param format The version of the layout of the archive, see {@link #FORMAT}
 * @param serverVersion The version of the server that wrote the archive
 * @param schemaVersion The version of the last database migration of that server, the rows of the archive have the columns of this schema
 * @param createdAt When the database snapshot of the archive was taken
 * @param createdBy The administrator that created the archive, {@code schedule} for a scheduled backup
 * @param kind {@link #FULL} or {@link #REPOSITORIES}
 * @param repositories The repositories of the archive
 * @param options The optional parts the archive carries
 * @param tables The number of rows per table
 * @param blobs The number of blobs, every content is stored once however many files share it
 * @param blobBytes The size of the blobs
 * @param secrets The secrets of a full backup below {@code secrets/}: {@code pepper} and the generated signing keys
 * @param grantSubjects The users and groups the grants of the archive name, {@code user:<name>} or {@code group:<name>}, empty for an archive without grants or of an older server
 */
public record BackupManifest(
	int format,
	@NonNull String serverVersion,
	@NonNull String schemaVersion,
	@NonNull Instant createdAt,
	@Nullable String createdBy,
	@NonNull String kind,
	@NonNull List<Archived> repositories,
	@NonNull BackupOptions options,
	@NonNull Map<String, Long> tables,
	long blobs,
	long blobBytes,
	@NonNull List<String> secrets,
	@NonNull List<String> grantSubjects
) {

	/**
	 * The version of the archive layout this server writes, it is raised when the layout changes, and every older version stays readable.<br>
	 */
	public static final int FORMAT = 1;
	public static final String FULL = "full";
	public static final String REPOSITORIES = "repositories";
	public static final String ENTRY = "manifest.json";

	public BackupManifest {
		Objects.requireNonNull(serverVersion, "Server version must not be null");
		Objects.requireNonNull(schemaVersion, "Schema version must not be null");
		Objects.requireNonNull(createdAt, "Created at must not be null");
		Objects.requireNonNull(kind, "Kind must not be null");
		repositories = List.copyOf(Objects.requireNonNullElse(repositories, List.of()));
		options = Objects.requireNonNullElse(options, BackupOptions.DEFAULT);
		tables = Map.copyOf(Objects.requireNonNullElse(tables, Map.of()));
		secrets = List.copyOf(Objects.requireNonNullElse(secrets, List.of()));
		grantSubjects = List.copyOf(Objects.requireNonNullElse(grantSubjects, List.of()));
	}

	public boolean full() {
		return FULL.equals(this.kind);
	}

	/**
	 * A repository of the archive.<br>
	 *
	 * @param kind {@code LOCAL}, {@code REMOTE} or {@code VIRTUAL}
	 * @param members The members of a virtual repository in their order
	 */
	public record Archived(@NonNull String name, @NonNull String type, @NonNull String kind, @NonNull List<String> members) {

		public Archived {
			Objects.requireNonNull(name, "Name must not be null");
			Objects.requireNonNull(type, "Type must not be null");
			Objects.requireNonNull(kind, "Kind must not be null");
			members = List.copyOf(Objects.requireNonNullElse(members, List.of()));
		}
	}
}
