package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;

import java.io.IOException;
import java.util.List;

/**
 * The storage locations the {@link BlobStore} reads from and writes to, see {@link StorageService}.<br>
 */
public interface BlobLocations {
	
	/**
	 * The backend of a location.<br>
	 *
	 * @throws StorageUnavailableException If the location is unknown or its backend can not be created
	 */
	@NonNull
	StorageBackend backend(@NonNull String location) throws IOException;
	
	/**
	 * Fails unless content may be deleted from the location now, checked before every sweep and deletion of copies.<br>
	 *
	 * @throws StorageUnavailableException If the location can not be reached or its root does not hold its own marker
	 */
	void requireDeletable(@NonNull String location) throws IOException;
	
	/**
	 * The id of the location new blobs are written to.<br>
	 */
	@NonNull
	String writeTarget();
	
	/**
	 * The ids of all locations.<br>
	 */
	@NonNull
	List<String> locations();
	
	/**
	 * The name of a location for messages, the id if it is unknown.<br>
	 */
	@NonNull
	String name(@NonNull String location);
}
