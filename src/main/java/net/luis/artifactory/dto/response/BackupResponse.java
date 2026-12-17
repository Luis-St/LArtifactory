package net.luis.artifactory.dto.response;

import net.luis.artifactory.backup.*;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * An archive of the backup directory.<br>
 *
 * @param origin {@code export}, {@code schedule} or {@code upload}
 * @param status {@code queued}, {@code running}, {@code completed} or {@code failed}, the state of the export or the upload
 * @param fileName The name the archive is downloaded as
 * @param kind {@code full} or {@code repositories}, null for an encrypted upload that was not inspected yet
 * @param manifest The manifest, null until the export completed or for an encrypted upload that was not inspected yet
 * @param progress The progress of the running export or import, null if none runs
 * @param lastImport The last import of the archive with its report
 * @param lastVerify The last verification of the archive
 */
public record BackupResponse(
	@NonNull String id,
	@NonNull String origin,
	@NonNull String status,
	@NonNull String fileName,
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
	Progress.@Nullable Snapshot progress,
	@Nullable ImportReport lastImport,
	@Nullable Verification lastVerify
) {
	
	@NonNull
	public static BackupResponse of(@NonNull BackupArchive archive, Progress.@Nullable Snapshot progress) {
		return new BackupResponse(archive.id(), archive.origin(), archive.status(), archive.fileName(), archive.createdAt(), archive.createdBy(), archive.finishedAt(), archive.size(), archive.encrypted(),
			archive.kind(), archive.repositories(), archive.options(), archive.manifest(), archive.error(), archive.warnings(), progress, archive.lastImport(), archive.lastVerify());
	}
}
