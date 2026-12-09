package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.*;
import java.nio.channels.Channels;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Objects;
import java.util.stream.Stream;

/**
 * Stores blobs in a directory of the local file system, {@code <root>/blobs/ab/cd/<sha256>}.<br>
 * The directory may be a network share the operator mounted (CIFS/SMB, sshfs, WebDAV through davfs or rclone), so those need no protocol code.<br>
 * The layout is the one of the blob storage before storage locations existed, an existing installation keeps its files where they are.<br>
 */
public class LocalStorageBackend implements StorageBackend {

	private static final byte[] PROBE = "LArtifactory storage probe".getBytes(StandardCharsets.UTF_8);
	private final Path root;
	private final Path blobRoot;

	/**
	 * @param root The directory of the location, the blobs are stored in its subdirectory {@code blobs}
	 */
	public LocalStorageBackend(@NonNull Path root) {
		this.root = Objects.requireNonNull(root, "Root must not be null").toAbsolutePath().normalize();
		this.blobRoot = this.root.resolve("blobs");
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

	@Override
	public void store(@NonNull Path file, @NonNull String sha256) throws IOException {
		Path target = this.path(sha256);
		this.requireRoot();
		if (Files.exists(target)) {
			return;
		}
		Files.createDirectories(target.getParent());
		try {
			Files.move(file, target, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			// The temporary directory is on another file system, the copy is written next to the blob and renamed within its directory
			Path partial = target.resolveSibling(StorageBackend.temporaryName(sha256));
			try {
				Files.copy(file, partial);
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
	public @NonNull Stream<StoredObject> list() throws IOException {
		this.requireRoot();
		if (!Files.isDirectory(this.blobRoot)) {
			return Stream.empty();
		}
		Stream<Path> paths = Files.walk(this.blobRoot, 3);
		return paths.filter(path -> StorageBackend.isDigest(path.getFileName().toString())).<StoredObject>mapMulti((path, consumer) -> {
			try {
				BasicFileAttributes attributes = Files.readAttributes(path, BasicFileAttributes.class);
				if (attributes.isRegularFile()) {
					consumer.accept(new StoredObject(path.getFileName().toString(), attributes.size(), attributes.lastModifiedTime().toInstant()));
				}
			} catch (IOException ignored) {
				// Deleted while the directory was listed
			}
		}).onClose(paths::close);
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
