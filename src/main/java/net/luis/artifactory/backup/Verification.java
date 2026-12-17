package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.Objects;

/**
 * The last verification of an archive, which reads the whole archive without importing it, kept with the archive.<br>
 *
 * @param status {@link BackupArchive#QUEUED}, {@link BackupArchive#RUNNING}, {@link BackupArchive#COMPLETED} or {@link BackupArchive#FAILED}
 * @param startedBy The administrator that started the verification
 * @param blobs The number of blobs whose sha256 matched
 * @param rows The number of rows that were counted against the manifest
 * @param error Why the archive is damaged or could not be read
 */
public record Verification(@NonNull String status, @NonNull Instant startedAt, @NonNull String startedBy, @Nullable Instant finishedAt, long blobs, long rows, @Nullable String error) {

	public Verification {
		Objects.requireNonNull(status, "Status must not be null");
		Objects.requireNonNull(startedAt, "Started at must not be null");
		Objects.requireNonNull(startedBy, "Started by must not be null");
	}

	public boolean busy() {
		return BackupArchive.QUEUED.equals(this.status) || BackupArchive.RUNNING.equals(this.status);
	}
}
