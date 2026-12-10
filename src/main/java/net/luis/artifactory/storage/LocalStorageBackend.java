package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Stores blobs in a directory of the local file system, {@code <root>/blobs/ab/cd/<sha256>}.<br>
 * The directory may be a network share the operator mounted (CIFS/SMB, sshfs, WebDAV through davfs or rclone), so those need no protocol code.<br>
 * The layout is the one of the blob storage before storage locations existed, an existing installation keeps its files where they are.<br>
 * <p>
 *     A backend that knows the marker of its location reads the marker file again right before every write and every rename of a written blob,
 *     so a share that was unmounted after the last cached check of the marker never receives a blob on its mount point. Reading the marker is
 *     one small local read, much cheaper than the write it guards.
 * </p>
 */
public class LocalStorageBackend implements StorageBackend {

	private static final byte[] PROBE = "LArtifactory storage probe".getBytes(StandardCharsets.UTF_8);
	private final Path root;
	private final Path blobRoot;
	private final @Nullable String marker;

	/**
	 * A backend without a marker check before writes, for the tests and for a location that is not stored yet.<br>
	 *
	 * @param root The directory of the location, the blobs are stored in its subdirectory {@code blobs}
	 */
	public LocalStorageBackend(@NonNull Path root) {
		this(root, null);
	}
	
	/**
	 * @param root The directory of the location, the blobs are stored in its subdirectory {@code blobs}
	 * @param marker The marker id of the location, checked before every write, null to not check it
	 */
	public LocalStorageBackend(@NonNull Path root, @Nullable String marker) {
		this.root = Objects.requireNonNull(root, "Root must not be null").toAbsolutePath().normalize();
		this.blobRoot = this.root.resolve("blobs");
		this.marker = marker;
	}

	@NonNull
	public Path root() {
		return this.root;
	}

	/**
	 * The file of a blob, whether it exists or not.<br>
	 *
	 * @throws IllegalArgumentException If the value is no sha256 digest
	 */
	@NonNull
	public Path path(@NonNull String sha256) {
		return this.root.resolve(StorageBackend.relativePath(sha256));
	}

	/**
	 * Fails if the directory of the location does not exist, e.g. because a network share is not mounted.<br>
	 * The directory is never created here, it would be created on the mount point of an unmounted share instead of the share.<br>
	 */
	private void requireRoot() throws StorageUnavailableException {
		if (!Files.isDirectory(this.root)) {
			throw new StorageUnavailableException("The storage directory " + this.root + " does not exist");
		}
	}

	/**
	 * Fails unless the root still holds the marker of the location, checked right before a write, see the class description.<br>
	 * The marker is only read here, never written: a missing marker is written by the check of the storage service, which knows whether the location holds blobs.<br>
	 *
	 * @throws StorageUnavailableException If the root does not hold the marker of the location, e.g. because the share was unmounted
	 */
	private void requireOwnMarker() throws IOException {
		if (this.marker == null) {
			return;
		}
		String found;
		try {
			found = this.readMarker();
		} catch (StorageUnavailableException e) {
			throw e;
		} catch (IOException e) {
			throw new StorageUnavailableException("The marker of the storage directory " + this.root + " can not be read: " + e.getMessage(), e);
		}
		if (!this.marker.equals(found)) {
			throw new StorageUnavailableException("The storage directory " + this.root + " does not hold the marker of its location any more, e.g. a share that was unmounted, nothing is written to it");
		}
	}

	@Override
	public void store(@NonNull Path file, @NonNull String sha256) throws IOException {
		Path target = this.path(sha256);
		this.requireRoot();
		if (Files.exists(target)) {
			return;
		}
		// Checked before the directories of the blob are created, they would otherwise be created on the mount point of an unmounted share
		this.requireOwnMarker();
		Files.createDirectories(target.getParent());
		try {
			this.requireOwnMarker();
			Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			// The temporary directory is on another file system, the copy is written next to the blob and renamed within its directory
			Path partial = target.resolveSibling(StorageBackend.temporaryName(sha256));
			try {
				Files.copy(file, partial);
				this.requireOwnMarker();
				Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
			} finally {
				Files.deleteIfExists(partial);
			}
		} catch (FileAlreadyExistsException e) {
			// Stored concurrently, the content is the same
		}
	}

	@Override
	public @NonNull String upload(@NonNull Path file, @NonNull String sha256) throws IOException {
		Path target = this.path(sha256);
		this.requireRoot();
		this.requireOwnMarker();
		Files.createDirectories(target.getParent());
		Path partial = target.resolveSibling(StorageBackend.temporaryName(sha256));
		Files.copy(file, partial);
		return this.root.relativize(partial).toString().replace('\\', '/');
	}
	
	@NonNull
	private Path part(@NonNull String part) {
		return this.root.resolve(StorageBackend.requirePart(part));
	}
	
	@Override
	public @NonNull InputStream openPart(@NonNull String part) throws IOException {
		return Files.newInputStream(this.part(part));
	}
	
	@Override
	public void commit(@NonNull String part, @NonNull String sha256) throws IOException {
		Path target = this.path(sha256);
		this.requireRoot();
		this.requireOwnMarker();
		Files.move(this.part(part), target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
	}
	
	@Override
	public void discard(@NonNull String part) {
		try {
			Files.deleteIfExists(this.part(part));
		} catch (IOException | IllegalArgumentException ignored) {}
	}
	
	@Override
	public @Nullable String readMarker() throws IOException {
		this.requireRoot();
		Path marker = this.root.resolve(MARKER_FILE);
		if (!Files.isRegularFile(marker)) {
			return null;
		}
		return Files.readString(marker, StandardCharsets.UTF_8).strip();
	}
	
	@Override
	public void writeMarker(@NonNull String marker) throws IOException {
		this.requireRoot();
		Path target = this.root.resolve(MARKER_FILE);
		Path partial = this.root.resolve(MARKER_FILE + "." + System.nanoTime() + ".part");
		try {
			Files.writeString(partial, marker + "\n", StandardCharsets.UTF_8);
			Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
		} finally {
			Files.deleteIfExists(partial);
		}
	}
	
	@Override
	public void deleteMarker() throws IOException {
		this.requireRoot();
		Files.deleteIfExists(this.root.resolve(MARKER_FILE));
	}
	
	@Override
	public boolean hasLayout() throws IOException {
		this.requireRoot();
		return Files.isDirectory(this.blobRoot);
	}
	
	@Override
	public @NonNull InputStream open(@NonNull String sha256, long offset) throws IOException {
		Path path = this.path(sha256);
		try {
			if (offset <= 0) {
				return Files.newInputStream(path);
			}
			SeekableByteChannel channel = Files.newByteChannel(path, StandardOpenOption.READ);
			try {
				channel.position(offset);
			} catch (IOException e) {
				channel.close();
				throw e;
			}
			return Channels.newInputStream(channel);
		} catch (NoSuchFileException e) {
			this.requireRoot();
			throw e;
		}
	}

	@Override
	public boolean exists(@NonNull String sha256) throws IOException {
		if (Files.exists(this.path(sha256))) {
			return true;
		}
		this.requireRoot();
		return false;
	}

	@Override
	public boolean delete(@NonNull String sha256) throws IOException {
		Path path = this.path(sha256);
		this.requireRoot();
		return Files.deleteIfExists(path);
	}

	@Override
	public @NonNull PrefixListing list(@NonNull String prefix) throws IOException {
		Path directory = this.blobRoot.resolve(StorageBackend.requirePrefix(prefix));
		this.requireRoot();
		List<StoredObject> blobs = new ArrayList<>();
		List<PrefixListing.Part> parts = new ArrayList<>();
		if (!Files.isDirectory(directory)) {
			return new PrefixListing(blobs, parts);
		}
		try (Stream<Path> paths = Files.walk(directory, 2)) {
			for (Path path : (Iterable<Path>) paths::iterator) {
				String name = path.getFileName().toString();
				BasicFileAttributes attributes;
				try {
					attributes = Files.readAttributes(path, BasicFileAttributes.class);
				} catch (IOException ignored) {
					// Deleted while the directory was listed
					continue;
				}
				if (!attributes.isRegularFile()) {
					continue;
				}
				if (StorageBackend.isDigest(name)) {
					blobs.add(new StoredObject(name, attributes.size(), attributes.lastModifiedTime().toInstant()));
				} else {
					PrefixListing.Part part = StorageBackend.part(this.root.relativize(path.getParent()).toString().replace('\\', '/'), name, attributes.lastModifiedTime().toInstant());
					if (part != null) {
						parts.add(part);
					}
				}
			}
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
		return new PrefixListing(blobs, parts);
	}
	
	@Override
	public boolean deletePart(@NonNull String part) throws IOException {
		Path path = this.part(part);
		this.requireRoot();
		return Files.deleteIfExists(path);
	}

	@Override
	public void test() throws IOException {
		this.requireRoot();
		Files.createDirectories(this.blobRoot);
		Path probe = this.blobRoot.resolve(".probe-" + System.nanoTime());
		try {
			Files.write(probe, PROBE);
			if (!Arrays.equals(PROBE, Files.readAllBytes(probe))) {
				throw new IOException("The probe file read back differs from the written one");
			}
		} finally {
			Files.deleteIfExists(probe);
		}
	}

	@Override
	public @Nullable StorageUsage usage() throws IOException {
		this.requireRoot();
		FileStore store = Files.getFileStore(this.root);
		return new StorageUsage(store.getUsableSpace(), store.getTotalSpace());
	}

	@Override
	public @NonNull Path localFile(@NonNull String sha256) {
		return this.path(sha256);
	}

	@Override
	public void close() {}
}
