package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Stores the content of blobs by their sha256 digest, in the layout {@code blobs/ab/cd/<sha256>} below the root of the backend.<br>
 * A backend only stores content, which blob is stored where is recorded by the {@link BlobStore}.<br>
 * Errors because the backend can not be reached are thrown as {@link StorageUnavailableException}, a missing blob as {@link java.nio.file.NoSuchFileException}.<br>
 */
public interface StorageBackend extends AutoCloseable {
	
	/**
	 * The name of the marker file in the root of every location, it holds the random marker id of the location.<br>
	 * A location only deletes content while its root holds its own marker, see {@link StorageService}.<br>
	 */
	String MARKER_FILE = ".lartifactory-location";
	/**
	 * The handle of an upload, the path of its temporary file relative to the root of the location.<br>
	 */
	Pattern PART_PATTERN = Pattern.compile("blobs/[0-9a-f]{2}/[0-9a-f]{2}/\\.[0-9a-f]{64}\\.[0-9a-f]+\\.part");
	
	/**
	 * Whether the value is a sha256 digest in lowercase hex, the only names a backend stores.<br>
	 */
	static boolean isDigest(@NonNull String value) {
		return value.length() == 64 && value.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'));
	}
	
	/**
	 * The path of a blob relative to the root of a backend.<br>
	 *
	 * @throws IllegalArgumentException If the value is no sha256 digest
	 */
	@NonNull
	static String relativePath(@NonNull String sha256) {
		if (!isDigest(sha256)) {
			throw new IllegalArgumentException("Invalid sha256: " + sha256);
		}
		return "blobs/" + sha256.substring(0, 2) + "/" + sha256.substring(2, 4) + "/" + sha256;
	}
	
	/**
	 * Checks that an upload handle names a temporary file of the blob layout, so a handle can never point outside of it.<br>
	 *
	 * @throws IllegalArgumentException If the handle is no upload handle
	 */
	@NonNull
	static String requirePart(@NonNull String part) {
		if (!PART_PATTERN.matcher(part).matches()) {
			throw new IllegalArgumentException("Invalid upload handle: " + part);
		}
		return part;
	}
	
	/**
	 * The prefix directories {@code blobs/00} to {@code blobs/ff} in order, the full sweep lists one of them at a time.<br>
	 */
	List<String> PREFIXES = IntStream.range(0, 256).mapToObj(i -> HexFormat.of().toHexDigits((byte) i)).toList();
	
	/**
	 * Checks that a value names a prefix directory, two lowercase hex digits.<br>
	 *
	 * @throws IllegalArgumentException If the value is no prefix
	 */
	@NonNull
	static String requirePrefix(@NonNull String prefix) {
		if (prefix.length() != 2 || !isDigest(prefix.repeat(32))) {
			throw new IllegalArgumentException("Invalid prefix: " + prefix);
		}
		return prefix;
	}
	
	/**
	 * The upload of a file name in the blob layout, null if the name is no temporary file of an upload.<br>
	 *
	 * @param directory The directory of the file relative to the root, {@code blobs/ab/cd}
	 */
	static PrefixListing.@Nullable Part part(@NonNull String directory, @NonNull String name, @NonNull Instant modified) {
		String part = directory + "/" + name;
		if (!PART_PATTERN.matcher(part).matches()) {
			return null;
		}
		return new PrefixListing.Part(part, name.substring(1, 65), modified);
	}
	
	/**
	 * A random name for a file that is written before it is renamed to its final name, never a digest so listings skip it.<br>
	 */
	@NonNull
	static String temporaryName(@NonNull String sha256) {
		return "." + sha256 + "." + HexFormat.of().toHexDigits(ThreadLocalRandom.current().nextLong()) + ".part";
	}
	
	/**
	 * Stores a completely written temporary file whose content has the given digest.<br>
	 * The content becomes visible under its final name at once, a half written blob is never visible.
	 * Content that is stored already is kept, blobs are content addressed.<br>
	 * The temporary file may be moved, the caller deletes it if it still exists afterwards.<br>
	 */
	void store(@NonNull Path file, @NonNull String sha256) throws IOException;
	
	/**
	 * Uploads a completely written temporary file whose content has the given digest under a temporary name next to its final name.<br>
	 * The upload is not visible as a blob until it is {@linkplain #commit(String, String) committed}, a storage migration copies and verifies
	 * a blob this way without holding the lock of the blob.<br>
	 *
	 * @return The handle of the upload, passed to {@link #openPart(String)}, {@link #commit(String, String)} and {@link #discard(String)}
	 */
	@NonNull
	String upload(@NonNull Path file, @NonNull String sha256) throws IOException;
	
	/**
	 * Opens an upload that was not committed yet, to verify it.<br>
	 */
	@NonNull
	InputStream openPart(@NonNull String part) throws IOException;
	
	/**
	 * Renames an upload to the final name of its blob, replacing content stored under that name.<br>
	 */
	void commit(@NonNull String part, @NonNull String sha256) throws IOException;
	
	/**
	 * Deletes an upload that is not committed, errors are ignored.<br>
	 */
	void discard(@NonNull String part);
	
	/**
	 * Reads the marker id from the {@linkplain #MARKER_FILE marker file} of the location.<br>
	 *
	 * @return The marker id, null if the location has no marker file
	 */
	@Nullable
	String readMarker() throws IOException;
	
	/**
	 * Writes the marker file of the location, never creating the root of a local location.<br>
	 */
	void writeMarker(@NonNull String marker) throws IOException;
	
	/**
	 * Deletes the marker file of the location, when the location is deleted.<br>
	 */
	void deleteMarker() throws IOException;
	
	/**
	 * Whether the root of the location has the {@code blobs} directory, the layout of a location that stored blobs before markers existed.<br>
	 */
	boolean hasLayout() throws IOException;
	
	/**
	 * Opens the content of a blob.<br>
	 *
	 * @param offset The first byte to read
	 */
	@NonNull
	InputStream open(@NonNull String sha256, long offset) throws IOException;
	
	@NonNull
	default InputStream open(@NonNull String sha256) throws IOException {
		return this.open(sha256, 0);
	}
	
	boolean exists(@NonNull String sha256) throws IOException;
	
	/**
	 * Deletes the content of a blob.<br>
	 *
	 * @return false if it was not stored
	 */
	boolean delete(@NonNull String sha256) throws IOException;
	
	/**
	 * Lists the blobs and the temporary files of uploads in one prefix directory {@code blobs/ab}, for the full sweep.<br>
	 * A location is listed one prefix at a time, so a location with many blobs is never listed into memory at once
	 * and a sweep that is interrupted continues with the next prefix.<br>
	 *
	 * @param prefix The first two hex digits of the digests, see {@link #PREFIXES}
	 * @throws IllegalArgumentException If the value is no prefix
	 */
	@NonNull
	PrefixListing list(@NonNull String prefix) throws IOException;
	
	/**
	 * Deletes a temporary file of an upload that was left behind, e.g. by a crash during an upload or a migration.<br>
	 *
	 * @return false if it did not exist (any more)
	 * @throws IllegalArgumentException If the handle is no upload handle
	 */
	boolean deletePart(@NonNull String part) throws IOException;
	
	/**
	 * Writes, reads back and deletes a probe file, to check that the backend works.<br>
	 *
	 * @throws IOException If one of the steps failed
	 */
	void test() throws IOException;
	
	/**
	 * The space of the file system behind the backend.<br>
	 *
	 * @return The usage, null if the backend can not tell
	 */
	@Nullable
	StorageUsage usage() throws IOException;
	
	/**
	 * The file of a blob on the local file system, for a backend that stores its content locally.<br>
	 *
	 * @return The file, null for a remote backend
	 */
	@Nullable
	default Path localFile(@NonNull String sha256) {
		return null;
	}
	
	@Override
	void close();
}
