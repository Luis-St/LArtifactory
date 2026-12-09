package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;

/**
 * Thrown when a storage backend can not be reached, e.g. a remote server is down, its host key changed or a share is not mounted.<br>
 * Requests that need the content of the backend answer {@code 503}.<br>
 */
public class StorageUnavailableException extends IOException {
	
	public StorageUnavailableException(@NonNull String message) {
		super(message);
	}
	
	public StorageUnavailableException(@NonNull String message, @Nullable Throwable cause) {
		super(message, cause);
	}
}
