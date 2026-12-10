package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;

import java.io.IOException;
import java.util.*;

/**
 * Fixed {@link BlobLocations} for the tests of the blob store.<br>
 */
final class FixedLocations implements BlobLocations {
	
	final Map<String, StorageBackend> backends = new LinkedHashMap<>();
	final Set<String> undeletable = new HashSet<>();
	String writeTarget;
	
	FixedLocations(@NonNull String writeTarget, @NonNull StorageBackend backend) {
		this.writeTarget = writeTarget;
		this.backends.put(writeTarget, backend);
	}
	
	@Override
	public @NonNull StorageBackend backend(@NonNull String location) throws IOException {
		StorageBackend backend = this.backends.get(location);
		if (backend == null) {
			throw new StorageUnavailableException("Unknown storage location " + location);
		}
		return backend;
	}
	
	@Override
	public void requireDeletable(@NonNull String location) throws IOException {
		if (this.undeletable.contains(location)) {
			throw new StorageUnavailableException("The root of " + location + " holds the marker of another location");
		}
		// Reading the marker fails for a location that can not be reached, like the check of the storage service
		this.backend(location).readMarker();
	}
	
	@Override
	public @NonNull String writeTarget() {
		return this.writeTarget;
	}
	
	@Override
	public @NonNull List<String> locations() {
		return List.copyOf(this.backends.keySet());
	}
	
	@Override
	public @NonNull String name(@NonNull String location) {
		return location;
	}
}
