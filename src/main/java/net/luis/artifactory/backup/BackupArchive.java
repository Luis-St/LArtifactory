package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * An archive in the backup directory with what is known about it, stored next to it as {@code <id>.json}.<br>
 *
 * @param id The id, also the name of its files in the backup directory
 * @param origin {@link #EXPORT}, {@link #SCHEDULE} or {@link #UPLOAD}
 * @param status {@link #QUEUED}, {@link #RUNNING}, {@link #COMPLETED} or {@link #FAILED}, the state of the export or the upload
 * @param createdAt When the archive was requested or uploaded
 * @param createdBy The administrator that requested or uploaded it, {@code schedule} for a scheduled backup
 * @param finishedAt When the export or the upload ended
 * @param size The size of the archive file in bytes
 * @param encrypted Whether the archive is encrypted with a passphrase
 * @param kind {@link BackupManifest#FULL} or {@link BackupManifest#REPOSITORIES}, null for an uploaded encrypted archive that was not inspected yet
 * @param repositories The requested repositories of an export of repositories
 * @param options The requested optional parts of an export
 * @param manifest The manifest, null until the export completed or for an encrypted upload that was not inspected yet
 * @param error Why the export or the upload failed
 * @param warnings What the export skipped, e.g. a blob missing from the storage
 * @param lastImport The last import of the archive, null if it was never imported
 * @param lastVerify The last verification of the archive, null if it was never verified
 */
public record BackupArchive(
	@NonNull String id,
	@NonNull String origin,
	@NonNull String status,
	@NonNull Instant createdAt,
	@Nullable String createdBy,
	@Nullable Instant finishedAt,
	long size,
	boolean encrypted,
	@Nullable String kind,
	@NonNull List<String> repositories,
	@Nullable BackupOptions options,
	@Nullable BackupManifest manifest,
	@Nullable String error,
	@NonNull List<String> warnings,
	@Nullable ImportReport lastImport,
	@Nullable Verification lastVerify
) {

	public static final String EXPORT = "export";
	public static final String SCHEDULE = "schedule";
	public static final String UPLOAD = "upload";
	public static final String QUEUED = "queued";
	public static final String RUNNING = "running";
	public static final String COMPLETED = "completed";
	public static final String FAILED = "failed";

	public BackupArchive {
		Objects.requireNonNull(id, "Id must not be null");
		Objects.requireNonNull(origin, "Origin must not be null");
		Objects.requireNonNull(status, "Status must not be null");
		Objects.requireNonNull(createdAt, "Created at must not be null");
		repositories = List.copyOf(Objects.requireNonNullElse(repositories, List.of()));
		warnings = List.copyOf(Objects.requireNonNullElse(warnings, List.of()));
	}

	/**
	 * Whether an export, an import or a verification of the archive is queued or running, the archive can not be deleted or imported meanwhile.<br>
	 */
	public boolean busy() {
		return QUEUED.equals(this.status) || RUNNING.equals(this.status) || this.lastImport != null && (QUEUED.equals(this.lastImport.status()) || RUNNING.equals(this.lastImport.status()))
			|| this.lastVerify != null && this.lastVerify.busy();
	}

	/**
	 * The name the archive is downloaded as.<br>
	 */
	@NonNull
	public String fileName() {
		return "lartifactory-" + Objects.requireNonNullElse(this.kind, "backup") + "-" + this.id + (this.encrypted ? ".tar.enc" : ".tar");
	}

	@NonNull
	public BackupArchive withStatus(@NonNull String status, @Nullable Instant finishedAt, long size, @Nullable BackupManifest manifest, @Nullable String error, @NonNull List<String> warnings) {
		return new BackupArchive(this.id, this.origin, status, this.createdAt, this.createdBy, finishedAt, size, this.encrypted, manifest == null ? this.kind : manifest.kind(), this.repositories, this.options,
			manifest == null ? this.manifest : manifest, error, warnings, this.lastImport, this.lastVerify);
	}

	@NonNull
	public BackupArchive withManifest(@NonNull BackupManifest manifest) {
		return new BackupArchive(this.id, this.origin, this.status, this.createdAt, this.createdBy, this.finishedAt, this.size, this.encrypted, manifest.kind(), this.repositories, this.options, manifest,
			this.error, this.warnings, this.lastImport, this.lastVerify);
	}

	@NonNull
	public BackupArchive withImport(@Nullable ImportReport report) {
		return new BackupArchive(this.id, this.origin, this.status, this.createdAt, this.createdBy, this.finishedAt, this.size, this.encrypted, this.kind, this.repositories, this.options, this.manifest,
			this.error, this.warnings, report, this.lastVerify);
	}

	@NonNull
	public BackupArchive withVerification(@Nullable Verification verification) {
		return new BackupArchive(this.id, this.origin, this.status, this.createdAt, this.createdBy, this.finishedAt, this.size, this.encrypted, this.kind, this.repositories, this.options, this.manifest,
			this.error, this.warnings, this.lastImport, verification);
	}
}
