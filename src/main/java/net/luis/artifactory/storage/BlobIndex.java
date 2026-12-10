package net.luis.artifactory.storage;

import net.luis.artifactory.database.entity.BlobDeletionEntity;
import net.luis.artifactory.database.entity.BlobEntity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Instant;
import java.util.List;

/**
 * Records which storage location holds the content of every blob and which copies of blobs are deleted later.<br>
 * Backed by the tables {@code blobs} and {@code blob_deletions}, see {@link DatabaseBlobIndex}.<br>
 */
public interface BlobIndex {
	
	@Nullable
	BlobEntity find(@NonNull String sha256) throws IOException;
	
	/**
	 * Records a blob, replacing the row of the same digest.<br>
	 */
	void put(@NonNull BlobEntity blob) throws IOException;
	
	/**
	 * Restarts the orphan grace period of a blob, the same content was stored again.<br>
	 */
	void touch(@NonNull String sha256, @NonNull Instant storedAt) throws IOException;
	
	/**
	 * Changes the location of a blob if it is still in the given location.<br>
	 *
	 * @return Whether the blob moved
	 */
	boolean move(@NonNull String sha256, @NonNull String from, @NonNull String to) throws IOException;
	
	void remove(@NonNull String sha256) throws IOException;
	
	/**
	 * Lists the blobs of a location ordered by digest.<br>
	 *
	 * @param after The digest after which the page starts, null for the first page
	 */
	@NonNull
	List<BlobEntity> list(@NonNull String location, @Nullable String after, int limit) throws IOException;
	
	/**
	 * Lists the digests of the blobs of a location that no file references and that were stored before the given time, ordered by digest.<br>
	 * The orphan sweep finds the blobs it deletes with this query alone, without listing the location.<br>
	 *
	 * @param storedBefore The end of the orphan grace period, younger blobs may belong to an upload that is not committed yet
	 * @param after The digest after which the page starts, null for the first page
	 */
	@NonNull
	List<String> unreferenced(@NonNull String location, @NonNull Instant storedBefore, @Nullable String after, int limit) throws IOException;
	
	/**
	 * Records that the copy of a blob in a location is deleted once it is due.<br>
	 */
	void scheduleDeletion(@NonNull String sha256, @NonNull String location, @NonNull Instant dueAt) throws IOException;
	
	boolean deletionPending(@NonNull String sha256, @NonNull String location) throws IOException;
	
	@NonNull
	List<BlobDeletionEntity> dueDeletions(@NonNull Instant now, int limit) throws IOException;
	
	void removeDeletion(@NonNull String sha256, @NonNull String location) throws IOException;
}
