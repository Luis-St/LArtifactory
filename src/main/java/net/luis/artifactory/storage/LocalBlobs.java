package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;

import java.io.IOException;
import java.io.InputStream;

/**
 * Gives the content of blobs as streams or local files, the latter for readers that need random access, e.g. to the central directory of a zip file.<br>
 */
public interface LocalBlobs {
	
	/**
	 * Calls the function with a local file of the content of the blob.<br>
	 * A blob of a local storage location is passed as the stored file itself, a blob of a remote location is downloaded into
	 * the temporary directory first and the download is deleted once the function returned.<br>
	 *
	 * @throws java.nio.file.NoSuchFileException If the blob is not stored
	 * @throws StorageUnavailableException If the location of the blob can not be reached
	 */
	<T, X extends Exception> T withLocalFile(@NonNull String sha256, @NonNull PathFunction<T, X> function) throws IOException, X;
	
	/**
	 * Opens the content of a blob as a stream, for readers that read it once from the start.<br>
	 *
	 * @throws java.nio.file.NoSuchFileException If the blob is not stored
	 */
	@NonNull
	InputStream open(@NonNull String sha256) throws IOException;
}
