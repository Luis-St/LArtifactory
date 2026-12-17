package net.luis.artifactory.config;

import net.luis.artifactory.auth.Pepper;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;

public record ServerConfig(
	int port,
	@Nullable String baseUrl,
	@NonNull Map<String, String> hostRepositories,
	@NonNull Path storagePath,
	@NonNull Path tempPath,
	long maxUploadSize,
	long maxBufferedUploadSize,
	@NonNull String adminUsername,
	@Nullable String adminPassword,
	boolean trustProxy,
	boolean apiDocsEnabled,
	int loginMaxFailures,
	int loginLockoutMinutes,
	int sessionHours,
	int sessionRememberDays,
	int npmTokenDays,
	@Nullable String passwordPepper,
	int mailCodeMinutes,
	int passwordResetMinutes,
	int maintenanceIntervalMinutes,
	int remoteMetadataTtlMinutes,
	int auditRetentionDays,
	@Nullable String debianSigningKey,
	@Nullable String debianSigningPassphrase,
	@NonNull List<String> debianArchitectures,
	@Nullable String mavenSigningKey,
	@Nullable String mavenSigningPassphrase,
	@NonNull Path backupPath,
	@Nullable String backupPassphrase,
	@Nullable String upstreamProxy
) {
	
	/**
	 * The shortest passphrase of the scheduled backups, the archives hold the password pepper and the upstream credentials.<br>
	 */
	public static final int MIN_BACKUP_PASSPHRASE_LENGTH = 12;
	
	public ServerConfig {
		Objects.requireNonNull(storagePath, "Storage path must not be null");
		Objects.requireNonNull(tempPath, "Temp path must not be null");
		Objects.requireNonNull(adminUsername, "Admin username must not be null");
		hostRepositories = Map.copyOf(Objects.requireNonNull(hostRepositories, "Host repositories must not be null"));
		
		if (port < 1 || port > 65535) {
			throw new ConfigException(EnvKeys.PORT + " must be between 1 and 65535, got: " + port);
		}
		if (maxUploadSize < 1) {
			throw new ConfigException(EnvKeys.MAX_UPLOAD_SIZE + " must be at least 1, got: " + maxUploadSize);
		}
		if (maxBufferedUploadSize < 1) {
			throw new ConfigException(EnvKeys.MAX_BUFFERED_UPLOAD_SIZE + " must be at least 1, got: " + maxBufferedUploadSize);
		}
		requireAtLeast(EnvKeys.LOGIN_MAX_FAILURES, loginMaxFailures, 1);
		requireAtLeast(EnvKeys.LOGIN_LOCKOUT_MINUTES, loginLockoutMinutes, 1);
		requireAtLeast(EnvKeys.SESSION_HOURS, sessionHours, 1);
		requireAtLeast(EnvKeys.SESSION_REMEMBER_DAYS, sessionRememberDays, 1);
		requireAtLeast(EnvKeys.NPM_TOKEN_DAYS, npmTokenDays, 0);
		requireAtLeast(EnvKeys.MAIL_CODE_MINUTES, mailCodeMinutes, 1);
		requireAtLeast(EnvKeys.PASSWORD_RESET_MINUTES, passwordResetMinutes, 1);
		if (passwordPepper != null) {
			if (passwordPepper.strip().startsWith(Pepper.BASE64_PREFIX)) {
				byte[] secret;
				try {
					secret = Pepper.decodeConfigured(passwordPepper);
				} catch (IllegalArgumentException e) {
					throw new ConfigException(EnvKeys.PASSWORD_PEPPER + " is not valid base64 after '" + Pepper.BASE64_PREFIX + "'");
				}
				if (secret.length < 32) {
					throw new ConfigException(EnvKeys.PASSWORD_PEPPER + " must decode to at least 32 bytes, got: " + secret.length);
				}
			} else if (passwordPepper.length() < 32) {
				throw new ConfigException(EnvKeys.PASSWORD_PEPPER + " must have at least 32 characters");
			}
		}
		requireAtLeast(EnvKeys.MAINTENANCE_INTERVAL, maintenanceIntervalMinutes, 1);
		requireAtLeast(EnvKeys.REMOTE_METADATA_TTL, remoteMetadataTtlMinutes, 0);
		requireAtLeast(EnvKeys.AUDIT_RETENTION_DAYS, auditRetentionDays, 0);
		debianArchitectures = List.copyOf(Objects.requireNonNull(debianArchitectures, "Debian architectures must not be null"));
		if (debianArchitectures.isEmpty()) {
			throw new ConfigException(EnvKeys.DEBIAN_ARCHITECTURES + " must name at least one architecture");
		}
		for (String architecture : debianArchitectures) {
			if (!architecture.matches("[a-z0-9][a-z0-9-]{0,31}") || "all".equals(architecture)) {
				throw new ConfigException(EnvKeys.DEBIAN_ARCHITECTURES + " contains an invalid architecture: " + architecture);
			}
		}
		Objects.requireNonNull(backupPath, "Backup path must not be null");
		if (backupPassphrase != null && backupPassphrase.length() < MIN_BACKUP_PASSPHRASE_LENGTH) {
			throw new ConfigException(EnvKeys.BACKUP_PASSPHRASE + " must have at least " + MIN_BACKUP_PASSPHRASE_LENGTH + " characters");
		}
		if (upstreamProxy != null && !upstreamProxy.isBlank()) {
			upstreamProxy = upstreamProxy.strip();
			if (upstreamProxyAddress(upstreamProxy) == null) {
				throw new ConfigException(EnvKeys.UPSTREAM_PROXY + " must be host:port, got: " + upstreamProxy);
			}
		} else {
			upstreamProxy = null;
		}
		if (baseUrl != null) {
			baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
		}
	}
	
	@NonNull
	public static ServerConfig from(@NonNull Env env) {
		Path storagePath = Path.of(env.string(EnvKeys.STORAGE_PATH, "data")).toAbsolutePath();
		String tempPath = env.optional(EnvKeys.TEMP_PATH);
		String backupPath = env.optional(EnvKeys.BACKUP_PATH);
		return new ServerConfig(
			env.integer(EnvKeys.PORT, 8080),
			env.optional(EnvKeys.BASE_URL),
			parseHostRepositories(env.optional(EnvKeys.HOST_REPOSITORIES)),
			storagePath,
			tempPath == null || tempPath.isBlank() ? storagePath.resolve("tmp") : Path.of(tempPath).toAbsolutePath(),
			env.integer(EnvKeys.MAX_UPLOAD_SIZE, 1024) * 1024L * 1024L,
			env.integer(EnvKeys.MAX_BUFFERED_UPLOAD_SIZE, 256) * 1024L * 1024L,
			env.string(EnvKeys.ADMIN_USERNAME, "admin"),
			env.optional(EnvKeys.ADMIN_PASSWORD),
			env.bool(EnvKeys.TRUST_PROXY, false),
			env.bool(EnvKeys.ENABLE_API_DOCS, false),
			env.integer(EnvKeys.LOGIN_MAX_FAILURES, 10),
			env.integer(EnvKeys.LOGIN_LOCKOUT_MINUTES, 15),
			env.integer(EnvKeys.SESSION_HOURS, 12),
			env.integer(EnvKeys.SESSION_REMEMBER_DAYS, 30),
			env.integer(EnvKeys.NPM_TOKEN_DAYS, 90),
			env.optional(EnvKeys.PASSWORD_PEPPER),
			env.integer(EnvKeys.MAIL_CODE_MINUTES, 10),
			env.integer(EnvKeys.PASSWORD_RESET_MINUTES, 30),
			env.integer(EnvKeys.MAINTENANCE_INTERVAL, 60),
			env.integer(EnvKeys.REMOTE_METADATA_TTL, 30),
			env.integer(EnvKeys.AUDIT_RETENTION_DAYS, 365),
			env.optional(EnvKeys.DEBIAN_SIGNING_KEY),
			env.optional(EnvKeys.DEBIAN_SIGNING_PASSPHRASE),
			parseList(env.string(EnvKeys.DEBIAN_ARCHITECTURES, "amd64,arm64,armhf,i386,ppc64el,riscv64,s390x")),
			env.optional(EnvKeys.MAVEN_SIGNING_KEY),
			env.optional(EnvKeys.MAVEN_SIGNING_PASSPHRASE),
			backupPath == null ? storagePath.resolve("backups") : Path.of(backupPath).toAbsolutePath(),
			env.optional(EnvKeys.BACKUP_PASSPHRASE),
			env.optional(EnvKeys.UPSTREAM_PROXY)
		);
	}
	
	/**
	 * Parses the http proxy of the remote repositories, {@code host:port}.<br>
	 *
	 * @return The unresolved address, null if the value is no valid {@code host:port}
	 */
	@Nullable
	public static InetSocketAddress upstreamProxyAddress(@NonNull String value) {
		int colon = value.lastIndexOf(':');
		if (colon <= 0 || colon == value.length() - 1) {
			return null;
		}
		String host = value.substring(0, colon);
		if (host.startsWith("[") && host.endsWith("]")) {
			host = host.substring(1, host.length() - 1);
		}
		try {
			int port = Integer.parseInt(value.substring(colon + 1));
			return port < 1 || port > 65535 || host.isBlank() ? null : InetSocketAddress.createUnresolved(host, port);
		} catch (NumberFormatException e) {
			return null;
		}
	}
	
	@NonNull
	private static List<String> parseList(@NonNull String value) {
		return Arrays.stream(value.split("[,\\s]+")).map(String::strip).filter(entry -> !entry.isEmpty()).distinct().toList();
	}
	
	private static void requireAtLeast(@NonNull String key, int value, int min) {
		if (value < min) {
			throw new ConfigException(key + " must be at least " + min + ", got: " + value);
		}
	}
	
	/**
	 * Parses a comma separated list of {@code host=repository} pairs.<br>
	 * Requests to a mapped host are served by the repository at the root path, e.g. {@code npm.example.com=npm-local}.<br>
	 */
	@NonNull
	private static Map<String, String> parseHostRepositories(@Nullable String value) {
		Map<String, String> mapping = new HashMap<>();
		if (value == null) {
			return mapping;
		}
		for (String entry : value.split(",")) {
			if (entry.isBlank()) {
				continue;
			}
			int equals = entry.indexOf('=');
			if (equals <= 0 || equals == entry.length() - 1) {
				throw new ConfigException(EnvKeys.HOST_REPOSITORIES + " entries must have the format host=repository, got: " + entry);
			}
			mapping.put(entry.substring(0, equals).strip().toLowerCase(Locale.ROOT), entry.substring(equals + 1).strip());
		}
		return mapping;
	}
}
