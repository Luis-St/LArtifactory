package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Objects;

/**
 * The content of the temporary directory.<br>
 *
 * @param directory The temporary directory
 * @param files The number of files
 * @param bytes The size of the files
 * @param oldest When the least recently modified file was modified, null if there is none
 * @param retained The number of files in use, e.g. by open OCI upload sessions, which are never cleared
 */
public record TemporaryFiles(@NonNull Path directory, long files, long bytes, @Nullable Instant oldest, int retained) {
	
	public TemporaryFiles {
		Objects.requireNonNull(directory, "Directory must not be null");
	}
	
	/**
	 * The result of clearing the temporary directory.<br>
	 *
	 * @param deletedFiles The number of deleted files
	 * @param deletedBytes The size of the deleted files
	 * @param skippedFiles The number of files kept because they are too young or in use
	 */
	public record Cleared(int deletedFiles, long deletedBytes, int skippedFiles) {}
}
