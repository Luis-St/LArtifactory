package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The result of an import of an archive, kept with the archive so it can be read after the import ended.<br>
 *
 * @param status {@link BackupArchive#QUEUED}, {@link BackupArchive#RUNNING}, {@link BackupArchive#COMPLETED} or {@link BackupArchive#FAILED}
 * @param mode {@link BackupManifest#FULL} for a restore of the instance, {@link BackupManifest#REPOSITORIES} for an import of repositories
 * @param conflict What an import of repositories does with a repository whose name exists, see {@link ImportRequest}
 * @param startedBy The administrator that started the import
 * @param repositories What happened to each repository of the archive
 * @param rows The number of imported rows per table
 * @param blobs The number of blobs stored from the archive
 * @param blobsPresent The number of blobs of the archive that were already stored, they are verified and not written again
 * @param warnings What the import skipped, e.g. a grant of a missing user
 * @param error Why the import failed, nothing was changed then
 */
public record ImportReport(
	@NonNull String status,
	@NonNull String mode,
	@Nullable String conflict,
	@NonNull Instant startedAt,
	@NonNull String startedBy,
	@Nullable Instant finishedAt,
	@NonNull List<Outcome> repositories,
	@NonNull Map<String, Long> rows,
	long blobs,
	long blobsPresent,
	@NonNull List<String> warnings,
	@Nullable String error
) {

	public static final String CREATED = "created";
	public static final String REPLACED = "replaced";
	public static final String RENAMED = "renamed";
	public static final String SKIPPED = "skipped";

	public ImportReport {
		Objects.requireNonNull(status, "Status must not be null");
		Objects.requireNonNull(mode, "Mode must not be null");
		Objects.requireNonNull(startedAt, "Started at must not be null");
		Objects.requireNonNull(startedBy, "Started by must not be null");
		repositories = List.copyOf(Objects.requireNonNullElse(repositories, List.of()));
		rows = Map.copyOf(Objects.requireNonNullElse(rows, Map.of()));
		warnings = List.copyOf(Objects.requireNonNullElse(warnings, List.of()));
	}

	/**
	 * What an import did with a repository of the archive.<br>
	 *
	 * @param name The name in the archive
	 * @param target The name it was imported as, null if it was skipped
	 * @param action {@link #CREATED}, {@link #REPLACED}, {@link #RENAMED} or {@link #SKIPPED}
	 * @param reason Why it was skipped or renamed
	 */
	public record Outcome(@NonNull String name, @Nullable String target, @NonNull String action, @Nullable String reason) {}
}
