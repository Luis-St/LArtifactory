package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The content of one prefix directory {@code blobs/ab} of a storage location, the unit the full sweep lists at a time.<br>
 *
 * @param blobs The stored blobs
 * @param parts The temporary files of uploads that were not renamed to their final name (yet)
 */
public record PrefixListing(@NonNull List<StoredObject> blobs, @NonNull List<Part> parts) {
	
	public PrefixListing {
		blobs = List.copyOf(blobs);
		parts = List.copyOf(parts);
	}
	
	/**
	 * A temporary file of an upload, named {@code .<sha256>.<random>.part} next to the final name of its blob.<br>
	 *
	 * @param part The handle of the upload, its path relative to the root of the location, see {@link StorageBackend#requirePart(String)}
	 * @param sha256 The digest of the blob the upload belongs to
	 * @param modified When the file was last written
	 */
	public record Part(@NonNull String part, @NonNull String sha256, @NonNull Instant modified) {
		
		public Part {
			StorageBackend.requirePart(Objects.requireNonNull(part, "Part must not be null"));
			Objects.requireNonNull(sha256, "Sha256 must not be null");
			Objects.requireNonNull(modified, "Modified must not be null");
		}
	}
}
