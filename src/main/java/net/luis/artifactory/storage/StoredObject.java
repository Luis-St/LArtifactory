package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;

import java.time.Instant;
import java.util.Objects;

/**
 * The content of a blob as a storage backend lists it.<br>
 *
 * @param sha256 The sha256 digest of the content
 * @param size The size in bytes
 * @param modified When the content was written
 */
public record StoredObject(@NonNull String sha256, long size, @NonNull Instant modified) {
	
	public StoredObject {
		Objects.requireNonNull(sha256, "Sha256 must not be null");
		Objects.requireNonNull(modified, "Modified must not be null");
	}
}
