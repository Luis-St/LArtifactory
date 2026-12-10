package net.luis.artifactory.dto.response;

import net.luis.artifactory.database.entity.StorageSweepEntity;
import net.luis.artifactory.storage.StorageBackend;
import net.luis.artifactory.storage.StorageSweepService;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * The full sweep of a storage location, which lists the location one prefix directory at a time.<br>
 *
 * @param requested Whether a sweep was started by hand and waits for the next run of the job
 * @param running Whether a sweep is in progress, it continues with every run of the job
 * @param sweptPrefixes The prefix directories the sweep in progress went through
 * @param totalPrefixes The prefix directories of a location, 256
 * @param startedAt When the sweep in progress or the last sweep started, null if the location was never swept
 * @param finishedAt When the last complete sweep finished, null if none did
 * @param deletedBlobs The orphans and stray copies the sweep in progress or the last sweep deleted
 * @param missingBlobs The blobs recorded in the location the sweep in progress or the last sweep did not find there
 * @param deletedParts The leftover temporary files of uploads the sweep in progress or the last sweep deleted
 */
public record StorageSweepResponse(
	boolean requested,
	boolean running,
	int sweptPrefixes,
	int totalPrefixes,
	@Nullable Instant startedAt,
	@Nullable Instant finishedAt,
	long deletedBlobs,
	long missingBlobs,
	long deletedParts
) {
	
	@NonNull
	public static StorageSweepResponse of(@NonNull StorageSweepEntity sweep) {
		return new StorageSweepResponse(sweep.requested(), sweep.nextPrefix() != null, StorageSweepService.sweptPrefixes(sweep), StorageBackend.PREFIXES.size(), sweep.startedAt(),
			sweep.finishedAt(), sweep.deletedBlobs(), sweep.missingBlobs(), sweep.deletedParts());
	}
}
