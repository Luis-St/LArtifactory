package net.luis.artifactory.storage;

import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.config.hosts.HostConfigEntryResolver;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHStatExtensionInfo;
import org.apache.sshd.sftp.client.extensions.openssh.OpenSSHStatPathExtension;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import net.luis.artifactory.settings.Setting;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntSupplier;

/**
 * Stores blobs on a server reached over sftp, {@code <base directory>/blobs/ab/cd/<sha256>}, e.g. a sub account of a Hetzner Storage Box.<br>
 * <p>
 *     One ssh session is opened on first use and reused, it carries a pool of at most {@link #MAX_CHANNELS} sftp channels, downloads use one less so writes and migrations are never starved.
 *     A broken channel is closed alone and the operation is retried once on another channel, the session is only replaced once it is closed itself.
 *     The host key of the server is pinned, a server with another host key is rejected.
 *     A blob is uploaded under a temporary name in its target directory and renamed afterwards, so a half written blob is never visible.
 * </p>
 * <p>
 *     Unlike a local location the marker is not read again before every write, the cached check of the storage service is used.
 *     A remote directory does not disappear the way an unmounted share does, where the empty mount point silently takes the writes on the local disk,
 *     and a base directory that was removed or renamed on the server makes a write fail, because its directories are known and never created again.
 *     Reading the marker would cost a round trip per blob over the internet, which is not worth it for a case that ends in a failed write anyway.
 * </p>
 */
public class SftpStorageBackend implements StorageBackend {

	private static final Logger LOGGER = LoggerFactory.getLogger(SftpStorageBackend.class);
	/**
	 * The concurrent sftp channels of one location, OpenSSH allows 10 sessions per connection by default (MaxSessions).<br>
	 * Downloads may use one channel less, so writes and migrations always get a channel while clients download.<br>
	 */
	public static final Setting<Long> MAX_CHANNELS = Setting.number("storage.sftp.max-channels", "Storage", "Sftp channels per location",
		"Concurrent sftp channels of the one ssh session of an sftp location, downloads use at most one less so writes and migrations are never starved, "
			+ "OpenSSH allows 10 by default", 8L, 2, 64, "");
	public static final int DEFAULT_MAX_CHANNELS = 8;
	public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(15);
	private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(10);
	private static final byte[] PROBE = "LArtifactory storage probe".getBytes(StandardCharsets.UTF_8);
	private static final int BUFFER_SIZE = 64 * 1024;
	private final SftpLocationConfig config;
	private final Duration timeout;
	private final IntSupplier maxChannels;
	private final Object channelLock = new Object();
	private int channelsInUse;
	private int downloadsInUse;
	private volatile boolean failNextOperation;
	private final Deque<SftpClient> idle = new ConcurrentLinkedDeque<>();
	private final Set<String> directories = ConcurrentHashMap.newKeySet();
	private final AtomicReference<String> rejectedHostKey = new AtomicReference<>();
	private @Nullable SshClient client;
	private @Nullable ClientSession session;
	private volatile boolean closed;

	public SftpStorageBackend(@NonNull SftpLocationConfig config) {
		this(config, DEFAULT_TIMEOUT);
	}

	/**
	 * @param timeout The timeout of connecting, authenticating and waiting for a free channel
	 */
	public SftpStorageBackend(@NonNull SftpLocationConfig config, @NonNull Duration timeout) {
		this(config, timeout, () -> DEFAULT_MAX_CHANNELS);
	}
	
	/**
	 * @param timeout The timeout of connecting, authenticating and waiting for a free channel
	 * @param maxChannels The current maximum of concurrent channels, read whenever a channel is requested
	 */
	public SftpStorageBackend(@NonNull SftpLocationConfig config, @NonNull Duration timeout, @NonNull IntSupplier maxChannels) {
		this.config = Objects.requireNonNull(config, "Config must not be null");
		this.timeout = Objects.requireNonNull(timeout, "Timeout must not be null");
		this.maxChannels = Objects.requireNonNull(maxChannels, "Max channels must not be null");
	}

	/**
	 * Connects to a server and returns its host key without logging in, so an administrator can compare it before it is pinned.<br>
	 *
	 * @throws StorageUnavailableException If the server can not be reached
	 */
	@NonNull
	public static HostKey fetchHostKey(@NonNull String host, int port, @NonNull Duration timeout) throws StorageUnavailableException {
		AtomicReference<PublicKey> key = new AtomicReference<>();
		SshClient client = SshClient.setUpDefaultClient();
		client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
		// The key is only reported, the session is closed before any authentication
		client.setServerKeyVerifier((_, _, serverKey) -> {
			key.set(serverKey);
			return true;
		});
		client.start();
		try (ClientSession session = client.connect("host-key-probe", host, port).verify(timeout).getClientSession()) {
			session.waitFor(EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH, ClientSession.ClientSessionEvent.CLOSED, ClientSession.ClientSessionEvent.AUTHED), timeout);
		} catch (IOException e) {
			if (key.get() == null) {
				throw new StorageUnavailableException("Failed to connect to " + host + ":" + port + ": " + message(e), e);
			}
		} finally {
			client.stop();
		}
		PublicKey serverKey = key.get();
		if (serverKey == null) {
			throw new StorageUnavailableException("The server " + host + ":" + port + " sent no host key within " + timeout.toSeconds() + " seconds");
		}
		return new HostKey(HostKeys.type(serverKey), HostKeys.fingerprint(serverKey));
	}

	@NonNull
	private static String message(@NonNull Throwable e) {
		return Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName());
	}

	@NonNull
	private static IOException mapped(@NonNull SftpException e, @NonNull String path) {
		return switch (e.getStatus()) {
			case SftpConstants.SSH_FX_NO_SUCH_FILE, SftpConstants.SSH_FX_NO_SUCH_PATH -> new NoSuchFileException(path);
			case SftpConstants.SSH_FX_FILE_ALREADY_EXISTS -> new FileAlreadyExistsException(path);
			default -> e;
		};
	}

	private static void closeQuietly(@Nullable Closeable closeable) {
		if (closeable != null) {
			try {
				closeable.close();
			} catch (IOException ignored) {}
		}
	}

	@NonNull
	public SftpLocationConfig config() {
		return this.config;
	}

	/**
	 * The remote path of a file relative to the base directory.<br>
	 */
	@NonNull
	private String remote(@NonNull String relative) {
		String base = this.config.baseDirectory();
		if (base.isEmpty()) {
			return relative;
		}
		return base.endsWith("/") ? base + relative : base + "/" + relative;
	}

	@NonNull
	private String path(@NonNull String sha256) {
		return this.remote(StorageBackend.relativePath(sha256));
	}

	@NonNull
	private synchronized ClientSession session() throws IOException {
		if (this.closed) {
			throw new StorageUnavailableException("The storage location is closed");
		}
		if (this.session != null && this.session.isOpen() && this.session.isAuthenticated()) {
			return this.session;
		}
		this.resetSession();
		if (this.client == null) {
			SshClient client = SshClient.setUpDefaultClient();
			// The location alone decides host, port, user and keys, the ssh config of the user the server runs as must not redirect the connection
			client.setHostConfigEntryResolver(HostConfigEntryResolver.EMPTY);
			client.setServerKeyVerifier((_, _, key) -> {
				String actual = HostKeys.fingerprint(key);
				if (actual.equals(this.config.hostKeyFingerprint())) {
					return true;
				}
				this.rejectedHostKey.set(actual);
				LOGGER.warn("The host key of {}:{} has the fingerprint {}, expected {}, the connection is rejected", this.config.host(), this.config.port(), actual, this.config.hostKeyFingerprint());
				return false;
			});
			CoreModuleProperties.IO_CONNECT_TIMEOUT.set(client, this.timeout);
			CoreModuleProperties.AUTH_TIMEOUT.set(client, this.timeout);
			CoreModuleProperties.IDLE_TIMEOUT.set(client, IDLE_TIMEOUT);
			client.start();
			this.client = client;
		}
		this.rejectedHostKey.set(null);
		ClientSession session = null;
		try {
			session = this.client.connect(this.config.username(), this.config.host(), this.config.port()).verify(this.timeout).getClientSession();
			for (KeyPair pair : this.keyPairs()) {
				session.addPublicKeyIdentity(pair);
			}
			if (this.config.password() != null) {
				session.addPasswordIdentity(this.config.password());
			}
			session.auth().verify(this.timeout);
			this.session = session;
			return session;
		} catch (IOException e) {
			closeQuietly(session);
			String rejected = this.rejectedHostKey.get();
			if (rejected != null) {
				throw new StorageUnavailableException("The host key of " + this.config.host() + ":" + this.config.port() + " has the fingerprint " + rejected
					+ ", not the pinned " + this.config.hostKeyFingerprint(), e);
			}
			if (e instanceof StorageUnavailableException) {
				throw e;
			}
			throw new StorageUnavailableException("Failed to connect to " + this.config.host() + ":" + this.config.port() + ": " + message(e), e);
		}
	}

	/**
	 * Loads the private key on every connect, so a rotated key file is picked up.<br>
	 */
	@NonNull
	private List<KeyPair> keyPairs() throws StorageUnavailableException {
		if (!this.config.hasPrivateKey()) {
			return List.of();
		}
		String name = this.config.privateKeyPath() == null ? "inline private key" : this.config.privateKeyPath();
		FilePasswordProvider passwords = this.config.passphrase() == null ? FilePasswordProvider.EMPTY : FilePasswordProvider.of(this.config.passphrase());
		try (InputStream input = this.config.privateKeyPath() != null ? Files.newInputStream(Path.of(this.config.privateKeyPath()))
			: new ByteArrayInputStream(Objects.requireNonNull(this.config.privateKey()).getBytes(StandardCharsets.UTF_8))) {
			List<KeyPair> pairs = new ArrayList<>();
			Iterable<KeyPair> loaded = SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName(name), input, passwords);
			if (loaded != null) {
				loaded.forEach(pairs::add);
			}
			if (pairs.isEmpty()) {
				throw new StorageUnavailableException("The " + name + " contains no key");
			}
			return pairs;
		} catch (IOException | GeneralSecurityException e) {
			if (e instanceof StorageUnavailableException unavailable) {
				throw unavailable;
			}
			throw new StorageUnavailableException("Failed to load the " + name + ": " + message(e), e);
		}
	}

	private synchronized void resetSession() {
		SftpClient client;
		while ((client = this.idle.poll()) != null) {
			closeQuietly(client);
		}
		closeQuietly(this.session);
		this.session = null;
	}

	/**
	 * Waits for a free channel, a download only gets one while at least one more stays free for writes and migrations.<br>
	 */
	private void acquirePermit(boolean download) throws StorageUnavailableException {
		long deadline = System.nanoTime() + this.timeout.toNanos();
		synchronized (this.channelLock) {
			while (true) {
				int max = Math.max(2, this.maxChannels.getAsInt());
				if (this.channelsInUse < max && (!download || this.downloadsInUse < max - 1)) {
					this.channelsInUse++;
					if (download) {
						this.downloadsInUse++;
					}
					return;
				}
				long remaining = deadline - System.nanoTime();
				if (remaining <= 0) {
					throw new StorageUnavailableException("No sftp channel of " + this.config.host() + " became free within " + this.timeout.toSeconds() + " seconds");
				}
				try {
					TimeUnit.NANOSECONDS.timedWait(this.channelLock, remaining);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new StorageUnavailableException("Interrupted while waiting for an sftp channel", e);
				}
			}
		}
	}
	
	private void releasePermit(boolean download) {
		synchronized (this.channelLock) {
			this.channelsInUse--;
			if (download) {
				this.downloadsInUse--;
			}
			this.channelLock.notifyAll();
		}
	}
	
	/**
	 * Makes the next operation fail as if its channel broke, for the tests of the reconnect.<br>
	 */
	void failNextOperation() {
		this.failNextOperation = true;
	}
	
	/**
	 * The current ssh session, for the tests that a broken channel does not replace it.<br>
	 */
	@Nullable
	synchronized ClientSession currentSession() {
		return this.session;
	}

	@NonNull
	private SftpClient acquireClient() throws IOException {
		SftpClient client;
		while ((client = this.idle.poll()) != null) {
			if (client.isOpen()) {
				return client;
			}
			closeQuietly(client);
		}
		ClientSession session = this.session();
		try {
			return SftpClientFactory.instance().createSftpClient(session);
		} catch (IOException e) {
			// Only a closed session is replaced, other transfers on an open session keep running
			synchronized (this) {
				if (this.session == session && !session.isOpen()) {
					this.resetSession();
				}
			}
			throw new StorageUnavailableException("Failed to open an sftp channel to " + this.config.host() + ": " + message(e), e);
		}
	}

	private void releaseClient(@Nullable SftpClient client, boolean broken) {
		if (client == null) {
			return;
		}
		if (broken || !client.isOpen() || this.closed) {
			closeQuietly(client);
			synchronized (this) {
				if (this.session != null && !this.session.isOpen()) {
					this.resetSession();
				}
			}
		} else {
			this.idle.push(client);
		}
	}

	/**
	 * Runs an operation on a pooled channel, retried once on another channel if the channel broke.<br>
	 * A broken channel is closed alone, the session is only replaced once it is closed itself, so the other transfers keep running.<br>
	 */
	private <T> T withClient(@NonNull String path, @NonNull Operation<T> operation) throws IOException {
		for (int attempt = 0; ; attempt++) {
			this.acquirePermit(false);
			SftpClient client = null;
			boolean broken = false;
			try {
				client = this.acquireClient();
				if (this.failNextOperation) {
					this.failNextOperation = false;
					throw new IOException("Simulated broken channel");
				}
				return operation.apply(client);
			} catch (SftpException e) {
				// An error status of the server, the channel is still usable
				throw mapped(e, path);
			} catch (StorageUnavailableException | FileSystemException e) {
				throw e;
			} catch (IOException e) {
				broken = true;
				if (attempt > 0 || this.closed) {
					throw new StorageUnavailableException("The connection to " + this.config.host() + " failed: " + message(e), e);
				}
				LOGGER.debug("Sftp operation on {} failed, retrying on another channel", this.config.host(), e);
			} finally {
				this.releaseClient(client, broken);
				this.releasePermit(false);
			}
		}
	}

	private boolean exists(@NonNull SftpClient client, @NonNull String path) throws IOException {
		try {
			client.stat(path);
			return true;
		} catch (SftpException e) {
			if (mapped(e, path) instanceof NoSuchFileException) {
				return false;
			}
			throw e;
		}
	}

	/**
	 * Creates the directory and its parents if missing, directories known to exist are not checked again.<br>
	 */
	private void createDirectories(@NonNull SftpClient client, @NonNull String directory) throws IOException {
		if (directory.isEmpty() || "/".equals(directory) || this.directories.contains(directory)) {
			return;
		}
		if (!this.exists(client, directory)) {
			int slash = directory.lastIndexOf('/');
			if (slash > 0) {
				this.createDirectories(client, directory.substring(0, slash));
			}
			try {
				client.mkdir(directory);
			} catch (SftpException e) {
				// Created concurrently
				if (!this.exists(client, directory)) {
					throw e;
				}
			}
		}
		this.directories.add(directory);
	}

	@NonNull
	private static String parent(@NonNull String path) {
		int slash = path.lastIndexOf('/');
		return slash < 0 ? "" : path.substring(0, slash);
	}

	/**
	 * The handle of a new upload of a blob, a temporary name next to the final name of the blob.<br>
	 */
	@NonNull
	private static String newPart(@NonNull String sha256) {
		String target = StorageBackend.relativePath(sha256);
		return target.substring(0, target.lastIndexOf('/') + 1) + StorageBackend.temporaryName(sha256);
	}
	
	/**
	 * Uploads a local file to the remote path of an upload.<br>
	 */
	@NonNull
	private String uploadPart(@NonNull SftpClient client, @NonNull Path file, @NonNull String partial) throws IOException {
		this.createDirectories(client, parent(partial));
		try (OutputStream output = client.write(partial, BUFFER_SIZE)) {
			Files.copy(file, output);
		} catch (IOException e) {
			removeQuietly(client, partial);
			throw e;
		}
		return partial;
	}
	
	private static void removeQuietly(@NonNull SftpClient client, @NonNull String path) {
		try {
			client.remove(path);
		} catch (IOException ignored) {}
	}
	
	@Override
	public void store(@NonNull Path file, @NonNull String sha256) throws IOException {
		String target = this.path(sha256);
		this.withClient(target, client -> {
			if (this.exists(client, target)) {
				return null;
			}
			String partial = this.uploadPart(client, file, this.remote(newPart(sha256)));
			try {
				client.rename(partial, target);
			} catch (SftpException e) {
				removeQuietly(client, partial);
				// The target was stored concurrently, the content is the same
				if (!this.exists(client, target)) {
					throw e;
				}
			}
			return null;
		});
	}
	
	@Override
	public @NonNull String upload(@NonNull Path file, @NonNull String sha256) throws IOException {
		String part = newPart(sha256);
		String partial = this.remote(part);
		this.withClient(partial, client -> this.uploadPart(client, file, partial));
		return part;
	}
	
	@Override
	public @NonNull InputStream openPart(@NonNull String part) throws IOException {
		return this.openRemote(this.remote(StorageBackend.requirePart(part)), 0);
	}
	
	@Override
	public void commit(@NonNull String part, @NonNull String sha256) throws IOException {
		String partial = this.remote(StorageBackend.requirePart(part));
		String target = this.path(sha256);
		this.withClient(target, client -> {
			try {
				client.rename(partial, target, SftpClient.CopyMode.Overwrite);
			} catch (SftpException e) {
				// Servers without an overwriting rename, the old content is removed first
				if (!this.exists(client, target)) {
					throw e;
				}
				client.remove(target);
				client.rename(partial, target);
			}
			return null;
		});
	}
	
	@Override
	public void discard(@NonNull String part) {
		try {
			String partial = this.remote(StorageBackend.requirePart(part));
			this.withClient(partial, client -> {
				removeQuietly(client, partial);
				return null;
			});
		} catch (IOException | IllegalArgumentException ignored) {}
	}
	
	@Override
	public @Nullable String readMarker() throws IOException {
		String marker = this.remote(MARKER_FILE);
		return this.withClient(marker, client -> {
			try (InputStream input = client.read(marker)) {
				return new String(input.readNBytes(1024), StandardCharsets.UTF_8).strip();
			} catch (SftpException e) {
				if (mapped(e, marker) instanceof NoSuchFileException) {
					return null;
				}
				throw e;
			}
		});
	}
	
	@Override
	public void writeMarker(@NonNull String marker) throws IOException {
		String path = this.remote(MARKER_FILE);
		this.withClient(path, client -> {
			this.createDirectories(client, this.config.baseDirectory());
			try (OutputStream output = client.write(path)) {
				output.write((marker + "\n").getBytes(StandardCharsets.UTF_8));
			}
			return null;
		});
	}
	
	@Override
	public void deleteMarker() throws IOException {
		String path = this.remote(MARKER_FILE);
		this.withClient(path, client -> {
			removeQuietly(client, path);
			return null;
		});
	}
	
	@Override
	public boolean hasLayout() throws IOException {
		String path = this.remote("blobs");
		return this.withClient(path, client -> this.exists(client, path));
	}
	
	@Override
	public @NonNull InputStream open(@NonNull String sha256, long offset) throws IOException {
		return this.openRemote(this.path(sha256), offset);
	}
	
	/**
	 * Opens a remote file on a channel that stays with the stream until it is closed, downloads leave one channel free for writes.<br>
	 */
	@NonNull
	private InputStream openRemote(@NonNull String path, long offset) throws IOException {
		for (int attempt = 0; ; attempt++) {
			this.acquirePermit(true);
			SftpClient client = null;
			try {
				client = this.acquireClient();
				InputStream input;
				if (offset <= 0) {
					input = client.read(path, BUFFER_SIZE);
				} else {
					input = new PositionedInputStream(client, client.open(path, SftpClient.OpenMode.Read), offset);
				}
				return new ChannelInputStream(input, client);
			} catch (SftpException e) {
				this.releaseClient(client, false);
				this.releasePermit(true);
				throw mapped(e, path);
			} catch (StorageUnavailableException e) {
				this.releaseClient(client, true);
				this.releasePermit(true);
				throw e;
			} catch (IOException e) {
				this.releaseClient(client, true);
				this.releasePermit(true);
				if (attempt > 0 || this.closed) {
					throw new StorageUnavailableException("The connection to " + this.config.host() + " failed: " + message(e), e);
				}
			}
		}
	}
	
	@Override
	public boolean exists(@NonNull String sha256) throws IOException {
		String path = this.path(sha256);
		return this.withClient(path, client -> this.exists(client, path));
	}

	@Override
	public boolean delete(@NonNull String sha256) throws IOException {
		String path = this.path(sha256);
		return this.withClient(path, client -> {
			try {
				client.remove(path);
				return true;
			} catch (SftpException e) {
				if (mapped(e, path) instanceof NoSuchFileException) {
					return false;
				}
				throw e;
			}
		});
	}

	/**
	 * The names of the entries of a directory, an empty list if it does not exist.<br>
	 */
	@NonNull
	private List<SftpClient.DirEntry> readDirectory(@NonNull String directory) throws IOException {
		return this.withClient(directory, client -> {
			if (!this.exists(client, directory)) {
				return List.of();
			}
			List<SftpClient.DirEntry> entries = new ArrayList<>();
			for (SftpClient.DirEntry entry : client.readDir(directory)) {
				if (!".".equals(entry.getFilename()) && !"..".equals(entry.getFilename())) {
					entries.add(entry);
				}
			}
			return entries;
		});
	}

	private static boolean isPrefix(@NonNull String name) {
		return name.length() == 2 && StorageBackend.isDigest(name.repeat(32));
	}

	@Override
	public @NonNull PrefixListing list(@NonNull String prefix) throws IOException {
		String relative = "blobs/" + StorageBackend.requirePrefix(prefix);
		String directory = this.remote(relative);
		List<StoredObject> blobs = new ArrayList<>();
		List<PrefixListing.Part> parts = new ArrayList<>();
		// One directory listing per second level directory, the attributes of the entries come with it, so no file is stat'ed on its own
		for (SftpClient.DirEntry second : this.readDirectory(directory)) {
			if (!isPrefix(second.getFilename())) {
				continue;
			}
			String secondRelative = relative + "/" + second.getFilename();
			for (SftpClient.DirEntry entry : this.readDirectory(directory + "/" + second.getFilename())) {
				SftpClient.Attributes attributes = entry.getAttributes();
				if (!attributes.isRegularFile()) {
					continue;
				}
				Instant modified = attributes.getModifyTime() == null ? Instant.EPOCH : attributes.getModifyTime().toInstant();
				if (StorageBackend.isDigest(entry.getFilename())) {
					blobs.add(new StoredObject(entry.getFilename(), attributes.getSize(), modified));
				} else {
					PrefixListing.Part part = StorageBackend.part(secondRelative, entry.getFilename(), modified);
					if (part != null) {
						parts.add(part);
					}
				}
			}
		}
		return new PrefixListing(blobs, parts);
	}
	
	@Override
	public boolean deletePart(@NonNull String part) throws IOException {
		String path = this.remote(StorageBackend.requirePart(part));
		return this.withClient(path, client -> {
			try {
				client.remove(path);
				return true;
			} catch (SftpException e) {
				if (mapped(e, path) instanceof NoSuchFileException) {
					return false;
				}
				throw e;
			}
		});
	}

	@Override
	public void test() throws IOException {
		String probe = this.remote("blobs/.probe-" + System.nanoTime());
		this.withClient(probe, client -> {
			this.createDirectories(client, parent(probe));
			try {
				try (OutputStream output = client.write(probe)) {
					output.write(PROBE);
				}
				byte[] read;
				try (InputStream input = client.read(probe)) {
					read = input.readAllBytes();
				}
				if (!Arrays.equals(PROBE, read)) {
					throw new IOException("The probe file read back differs from the written one");
				}
			} finally {
				try {
					client.remove(probe);
				} catch (IOException ignored) {}
			}
			return null;
		});
	}

	@Override
	public @Nullable StorageUsage usage() throws IOException {
		String path = this.config.baseDirectory().isEmpty() ? "." : this.config.baseDirectory();
		return this.withClient(path, client -> {
			OpenSSHStatPathExtension extension = client.getExtension(OpenSSHStatPathExtension.class);
			if (extension == null || !extension.isSupported()) {
				return null;
			}
			OpenSSHStatExtensionInfo info = extension.stat(path);
			long blockSize = info.f_frsize > 0 ? info.f_frsize : info.f_bsize;
			return new StorageUsage(info.f_bavail * blockSize, info.f_blocks * blockSize);
		});
	}

	@Override
	public void close() {
		this.closed = true;
		synchronized (this) {
			this.resetSession();
			if (this.client != null) {
				this.client.stop();
				this.client = null;
			}
		}
	}

	/**
	 * The host key of a server.<br>
	 *
	 * @param type The type of the key, e.g. {@code ssh-ed25519}
	 * @param fingerprint The SHA256 fingerprint of the key
	 */
	public record HostKey(@NonNull String type, @NonNull String fingerprint) {}

	@FunctionalInterface
	private interface Operation<T> {

		T apply(@NonNull SftpClient client) throws IOException;
	}

	/**
	 * Holds the channel of an open download and returns it to the pool when the stream is closed.<br>
	 */
	private final class ChannelInputStream extends FilterInputStream {

		private final SftpClient client;
		private boolean closed;
		private boolean broken;

		private ChannelInputStream(@NonNull InputStream input, @NonNull SftpClient client) {
			super(input);
			this.client = client;
		}

		@Override
		public int read() throws IOException {
			try {
				return super.read();
			} catch (IOException e) {
				this.broken = !(e instanceof SftpException);
				throw e;
			}
		}

		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			try {
				return super.read(buffer, offset, length);
			} catch (IOException e) {
				this.broken = !(e instanceof SftpException);
				throw e;
			}
		}

		@Override
		public void close() throws IOException {
			if (this.closed) {
				return;
			}
			this.closed = true;
			try {
				super.close();
			} catch (IOException e) {
				this.broken = true;
			} finally {
				SftpStorageBackend.this.releaseClient(this.client, this.broken);
				SftpStorageBackend.this.releasePermit(true);
			}
		}
	}

	/**
	 * Reads a remote file from an offset on, for range requests.<br>
	 */
	private static final class PositionedInputStream extends InputStream {

		private final SftpClient client;
		private final SftpClient.CloseableHandle handle;
		private long position;

		private PositionedInputStream(@NonNull SftpClient client, SftpClient.@NonNull CloseableHandle handle, long position) {
			this.client = client;
			this.handle = handle;
			this.position = position;
		}

		@Override
		public int read() throws IOException {
			byte[] single = new byte[1];
			int read = this.read(single, 0, 1);
			return read < 0 ? -1 : single[0] & 0xff;
		}

		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			if (length == 0) {
				return 0;
			}
			int read = this.client.read(this.handle, this.position, buffer, offset, length);
			if (read > 0) {
				this.position += read;
			}
			return read <= 0 ? -1 : read;
		}

		@Override
		public void close() throws IOException {
			this.handle.close();
		}
	}
}
