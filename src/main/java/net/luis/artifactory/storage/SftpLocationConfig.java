package net.luis.artifactory.storage;

import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * A storage location on a server reached over sftp, e.g. a sub account of a Hetzner Storage Box.<br>
 * The host key is pinned, a connection to a server with another host key fails.<br>
 *
 * @param host The host name or address of the server
 * @param port The ssh port, 23 for the sftp access of a Hetzner Storage Box
 * @param username The user to log in as
 * @param baseDirectory The directory the blobs are stored below, relative to the directory the user starts in (the chroot of a sub account), empty for that directory
 * @param privateKeyPath An OpenSSH private key file on the server, e.g. a secret mounted read only
 * @param privateKey An OpenSSH private key given inline, stored in the database
 * @param passphrase The passphrase of the private key
 * @param password The password of the user
 * @param hostKeyFingerprint The SHA256 fingerprint of the host key of the server
 */
public record SftpLocationConfig(
	@NonNull String host,
	int port,
	@NonNull String username,
	@NonNull String baseDirectory,
	@Nullable String privateKeyPath,
	@Nullable String privateKey,
	@Nullable String passphrase,
	@Nullable String password,
	@NonNull String hostKeyFingerprint
) implements LocationConfig {

	public static final int DEFAULT_PORT = 22;
	private static final Pattern HOST = Pattern.compile("[A-Za-z0-9._:\\-\\[\\]]{1,253}");
	private static final int MAX_USERNAME_LENGTH = 128;
	private static final int MAX_DIRECTORY_LENGTH = 512;
	private static final int MAX_SECRET_LENGTH = 16 * 1024;

	public SftpLocationConfig {
		Objects.requireNonNull(host, "Host must not be null");
		Objects.requireNonNull(username, "Username must not be null");
		Objects.requireNonNull(baseDirectory, "Base directory must not be null");
		Objects.requireNonNull(hostKeyFingerprint, "Host key fingerprint must not be null");
	}

	@NonNull
	public static Builder builder() {
		return new Builder();
	}

	@NonNull
	static SftpLocationConfig fromJson(@NonNull ObjectNode node) {
		Builder builder = builder()
			.host(Json.text(node, "host"))
			.username(Json.text(node, "username"))
			.baseDirectory(Json.text(node, "baseDirectory"))
			.privateKeyPath(Json.text(node, "privateKeyPath"))
			.privateKey(Json.text(node, "privateKey"))
			.passphrase(Json.text(node, "passphrase"))
			.password(Json.text(node, "password"))
			.hostKeyFingerprint(Json.text(node, "hostKeyFingerprint"));
		if (node.path("port").isIntegralNumber()) {
			builder.port(node.get("port").intValue());
		}
		return builder.build();
	}

	@NonNull
	private static String required(@Nullable String value, @NonNull String name) {
		if (value == null || value.isBlank()) {
			throw new IllegalArgumentException("The " + name + " is required");
		}
		return value.strip();
	}

	/**
	 * @return The host without surrounding whitespace
	 * @throws IllegalArgumentException If the host is missing or no valid host name or address
	 */
	@NonNull
	public static String validateHost(@Nullable String host) {
		String value = required(host, "host");
		if (!HOST.matcher(value).matches()) {
			throw new IllegalArgumentException("Invalid host: " + value);
		}
		return value;
	}
	
	/**
	 * @throws IllegalArgumentException If the port is not between 1 and 65535
	 */
	public static void validatePort(int port) {
		if (port < 1 || port > 65535) {
			throw new IllegalArgumentException("The port must be between 1 and 65535");
		}
	}
	
	@Nullable
	private static String optional(@Nullable String value) {
		return value == null || value.isEmpty() ? null : value;
	}

	@Nullable
	private static String secret(@Nullable String value, @NonNull String name) {
		if (value == null || value.isEmpty()) {
			return null;
		}
		if (value.length() > MAX_SECRET_LENGTH) {
			throw new IllegalArgumentException("The " + name + " must have at most " + MAX_SECRET_LENGTH + " characters");
		}
		return value;
	}

	/**
	 * Whether the user logs in with a private key, from a file or given inline.<br>
	 */
	public boolean hasPrivateKey() {
		return this.privateKeyPath != null || this.privateKey != null;
	}

	/**
	 * A builder with all values of this configuration, to change some of them.<br>
	 */
	@NonNull
	public Builder toBuilder() {
		return builder().host(this.host).port(this.port).username(this.username).baseDirectory(this.baseDirectory).privateKeyPath(this.privateKeyPath)
			.privateKey(this.privateKey).passphrase(this.passphrase).password(this.password).hostKeyFingerprint(this.hostKeyFingerprint);
	}

	@Override
	public @NonNull String type() {
		return SFTP;
	}

	@Override
	public @NonNull ObjectNode toJson() {
		ObjectNode node = Json.object();
		node.put("host", this.host);
		node.put("port", this.port);
		node.put("username", this.username);
		node.put("baseDirectory", this.baseDirectory);
		node.put("privateKeyPath", this.privateKeyPath);
		node.put("privateKey", this.privateKey);
		node.put("passphrase", this.passphrase);
		node.put("password", this.password);
		node.put("hostKeyFingerprint", this.hostKeyFingerprint);
		return node;
	}

	/**
	 * Hides the secrets, the configuration is part of exceptions and log messages.<br>
	 */
	@Override
	public @NonNull String toString() {
		return "SftpLocationConfig[" + this.username + "@" + this.host + ":" + this.port + "/" + this.baseDirectory + "]";
	}

	public static final class Builder {

		private @Nullable String host;
		private int port = DEFAULT_PORT;
		private @Nullable String username;
		private @Nullable String baseDirectory;
		private @Nullable String privateKeyPath;
		private @Nullable String privateKey;
		private @Nullable String passphrase;
		private @Nullable String password;
		private @Nullable String hostKeyFingerprint;

		private Builder() {}

		@NonNull
		public Builder host(@Nullable String host) {
			this.host = host;
			return this;
		}

		@NonNull
		public Builder port(int port) {
			this.port = port;
			return this;
		}

		@NonNull
		public Builder username(@Nullable String username) {
			this.username = username;
			return this;
		}

		@NonNull
		public Builder baseDirectory(@Nullable String baseDirectory) {
			this.baseDirectory = baseDirectory;
			return this;
		}

		/**
		 * The key file on the server, it replaces an inline key.<br>
		 */
		@NonNull
		public Builder privateKeyPath(@Nullable String privateKeyPath) {
			this.privateKeyPath = privateKeyPath;
			return this;
		}

		/**
		 * The inline key, it replaces a key file.<br>
		 */
		@NonNull
		public Builder privateKey(@Nullable String privateKey) {
			this.privateKey = privateKey;
			return this;
		}

		@NonNull
		public Builder passphrase(@Nullable String passphrase) {
			this.passphrase = passphrase;
			return this;
		}

		@NonNull
		public Builder password(@Nullable String password) {
			this.password = password;
			return this;
		}

		@NonNull
		public Builder hostKeyFingerprint(@Nullable String hostKeyFingerprint) {
			this.hostKeyFingerprint = hostKeyFingerprint;
			return this;
		}

		/**
		 * @throws IllegalArgumentException If a value is missing or invalid, no authentication or two private keys are configured
		 */
		@NonNull
		public SftpLocationConfig build() {
			String host = validateHost(this.host);
			validatePort(this.port);
			String username = required(this.username, "username");
			if (username.length() > MAX_USERNAME_LENGTH || username.chars().anyMatch(c -> c <= ' ' || c == '@' || c == ':')) {
				throw new IllegalArgumentException("Invalid username: " + username);
			}
			String baseDirectory = this.baseDirectory();
			String keyPath = optional(this.privateKeyPath == null ? null : this.privateKeyPath.strip());
			if (keyPath != null) {
				try {
					if (!Path.of(keyPath).isAbsolute()) {
						throw new IllegalArgumentException("The private key path must be absolute");
					}
				} catch (InvalidPathException e) {
					throw new IllegalArgumentException("Invalid private key path: " + e.getMessage());
				}
			}
			String key = secret(this.privateKey == null ? null : this.privateKey.strip(), "private key");
			if (keyPath != null && key != null) {
				throw new IllegalArgumentException("Configure the private key either as a file path or inline, not both");
			}
			if (key != null && !key.startsWith("-----BEGIN ")) {
				throw new IllegalArgumentException("The private key must be in the OpenSSH or PEM format, starting with -----BEGIN");
			}
			String passphrase = secret(this.passphrase, "passphrase");
			if (passphrase != null && keyPath == null && key == null) {
				throw new IllegalArgumentException("A passphrase needs a private key");
			}
			String password = secret(this.password, "password");
			if (keyPath == null && key == null && password == null) {
				throw new IllegalArgumentException("Configure a private key (recommended) or a password");
			}
			return new SftpLocationConfig(host, this.port, username, baseDirectory, keyPath, key, passphrase, password, HostKeys.normalize(this.hostKeyFingerprint));
		}

		@NonNull
		private String baseDirectory() {
			if (this.baseDirectory == null || this.baseDirectory.isBlank()) {
				return "";
			}
			String value = this.baseDirectory.strip();
			while (value.endsWith("/") && value.length() > 1) {
				value = value.substring(0, value.length() - 1);
			}
			if (value.length() > MAX_DIRECTORY_LENGTH || value.chars().anyMatch(c -> c < ' ' || c == '\\')) {
				throw new IllegalArgumentException("Invalid base directory: " + value);
			}
			for (String part : value.split("/")) {
				if ("..".equals(part)) {
					throw new IllegalArgumentException("The base directory must not contain '..'");
				}
			}
			return value;
		}
	}
}
