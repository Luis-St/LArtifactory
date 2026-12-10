package net.luis.artifactory.storage;

import net.luis.artifactory.database.entity.BlobDeletionEntity;
import net.luis.artifactory.database.entity.BlobEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * A {@link BlobIndex} in memory for the tests of the blob store.<br>
 */
final class MemoryBlobIndex implements BlobIndex {
	
	final Map<String, BlobEntity> blobs = new ConcurrentSkipListMap<>();
	final Map<String, BlobDeletionEntity> deletions = new ConcurrentHashMap<>();
	/**
	 * The digests the files of the tests reference, the database index finds the unreferenced blobs with a join on the files.<br>
	 */
	final Set<String> referenced = ConcurrentHashMap.newKeySet();
	
	private static String key(String sha256, String location) {
		return sha256 + "/" + location;
	}
	
	@Override
	public @Nullable BlobEntity find(@NonNull String sha256) {
		return this.blobs.get(sha256);
	}
	
	@Override
	public void put(@NonNull BlobEntity blob) {
		this.blobs.put(blob.sha256(), blob);
	}
	
	@Override
	public void touch(@NonNull String sha256, @NonNull Instant storedAt) {
		this.blobs.computeIfPresent(sha256, (_, blob) -> new BlobEntity(sha256, blob.location(), blob.size(), storedAt));
	}
	
	@Override
	public synchronized boolean move(@NonNull String sha256, @NonNull String from, @NonNull String to) {
		BlobEntity blob = this.blobs.get(sha256);
		if (blob == null || !blob.location().equals(from)) {
			return false;
		}
		this.blobs.put(sha256, new BlobEntity(sha256, to, blob.size(), blob.storedAt()));
		return true;
	}
	
	@Override
	public void remove(@NonNull String sha256) {
		this.blobs.remove(sha256);
	}
	
	@Override
	public @NonNull List<BlobEntity> list(@NonNull String location, @Nullable String after, int limit) {
		return this.blobs.values().stream().filter(blob -> blob.location().equals(location) && (after == null || blob.sha256().compareTo(after) > 0)).limit(limit).toList();
	}
	
	@Override
	public @NonNull List<String> unreferenced(@NonNull String location, @NonNull Instant storedBefore, @Nullable String after, int limit) {
		return this.blobs.values().stream()
			.filter(blob -> blob.location().equals(location) && blob.storedAt().isBefore(storedBefore) && !this.referenced.contains(blob.sha256()))
			.map(BlobEntity::sha256)
			.filter(sha256 -> after == null || sha256.compareTo(after) > 0)
			.limit(limit)
			.toList();
	}
	
	@Override
	public void scheduleDeletion(@NonNull String sha256, @NonNull String location, @NonNull Instant dueAt) {
		this.deletions.put(key(sha256, location), new BlobDeletionEntity(sha256, location, dueAt));
	}
	
	@Override
	public boolean deletionPending(@NonNull String sha256, @NonNull String location) {
		return this.deletions.containsKey(key(sha256, location));
	}
	
	@Override
	public @NonNull List<BlobDeletionEntity> dueDeletions(@NonNull Instant now, int limit) {
		return this.deletions.values().stream().filter(deletion -> deletion.dueAt().isBefore(now)).limit(limit).toList();
	}
	
	@Override
	public void removeDeletion(@NonNull String sha256, @NonNull String location) {
		this.deletions.remove(key(sha256, location));
	}
}
