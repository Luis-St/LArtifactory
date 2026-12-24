package net.luis.artifactory.auth;

import net.luis.artifactory.database.entity.*;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static net.luis.artifactory.database.Tables.*;

public class UserService {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(UserService.class);
	
	/**
	 * Prefix of session secrets, sessions are only accepted as bearer token.<br>
	 */
	public static final String SESSION_PREFIX = "las_";
	/**
	 * The sessions of the registry token flow one user keeps at most.<br>
	 */
	static final int MAX_REGISTRY_SESSIONS = 50;
	/**
	 * The file in the storage directory that receives the generated password of the initial administrator.<br>
	 */
	public static final String INITIAL_PASSWORD_FILE = "initial-admin-password";
	
	private final SqlDatabase database;
	private final PasswordHasher hasher;
	
	public UserService(@NonNull SqlDatabase database, @NonNull PasswordHasher hasher) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.hasher = Objects.requireNonNull(hasher, "Password hasher must not be null");
	}
	
	@NonNull
	public static String hashToken(@NonNull String secret) {
		return net.luis.artifactory.storage.BlobStore.sha256Hex(secret);
	}
	
	@NonNull
	public PasswordHasher hasher() {
		return this.hasher;
	}
	
	/**
	 * Creates the initial administrator if there is no user yet.<br>
	 * Without a configured password one is generated and written to {@value #INITIAL_PASSWORD_FILE} in the storage directory, readable only by the owner.
	 * It is not written to the log, logs are often collected centrally and kept longer than the initial password stays unchanged.<br>
	 *
	 * @param storagePath The directory the generated password is written to
	 */
	public void bootstrapAdmin(@NonNull String username, @Nullable String password, @NonNull Path storagePath) throws SqlException {
		if (this.database.from(USERS).select().count() > 0) {
			return;
		}
		
		String effectivePassword = password;
		if (effectivePassword == null) {
			effectivePassword = PasswordHasher.randomSecret(18);
			Path file = storagePath.resolve(INITIAL_PASSWORD_FILE);
			try {
				writePrivate(file, effectivePassword + "\n");
			} catch (IOException e) {
				throw new UncheckedIOException("Failed to write the generated password of the initial administrator to " + file, e);
			}
			LOGGER.warn("No admin password configured, the generated password of user '{}' is in {}, delete the file after signing in and changing the password", username, file);
		}
		this.create(username, effectivePassword, true);
		LOGGER.info("Created initial admin user '{}'", username);
	}
	
	/**
	 * Creates the file readable only by the owner from the start, on file systems with posix permissions, an existing file is replaced.<br>
	 */
	private static void writePrivate(@NonNull Path file, @NonNull String content) throws IOException {
		Files.createDirectories(file.toAbsolutePath().getParent());
		Files.deleteIfExists(file);
		if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
			Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
			Files.writeString(file, content, StandardCharsets.UTF_8, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
		} else {
			Files.writeString(file, content, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
		}
	}
	
	@NonNull
	public List<UserEntity> list() throws SqlException {
		return this.database.from(USERS).select().orderBy(USER_NAME.ascending()).fetch();
	}
	
	@Nullable
	public UserEntity get(@NonNull String username) throws SqlException {
		return this.database.from(USERS).select().where(Sql.equalTo(USER_NAME, username)).fetchOneOrNull();
	}
	
	@NonNull
	public UserEntity create(@NonNull String username, @NonNull String password, boolean admin) throws SqlException {
		UserEntity user = new UserEntity(username, this.hasher.hash(password), admin, Instant.now());
		this.database.from(USERS).insert(user).execute();
		return user;
	}
	
	public void update(@NonNull String username, @Nullable String password, @Nullable Boolean admin) throws SqlException {
		if (password == null && admin == null) {
			return;
		}
		var update = this.database.from(USERS).update();
		if (password != null) {
			update = update.set(USER_PASSWORD_HASH, this.hasher.hash(password));
		}
		if (admin != null) {
			update = update.set(USER_ADMIN, admin);
		}
		update.where(Sql.equalTo(USER_NAME, username)).execute();
	}
	
	/**
	 * Replaces the stored hash of a verified password, used to upgrade hashes created without the pepper on login.<br>
	 */
	public void rehash(@NonNull String username, @NonNull String password, @NonNull String verifiedHash) throws SqlException {
		this.database.from(USERS).update().set(USER_PASSWORD_HASH, this.hasher.hash(password))
			.where(SqlCondition.allOf(Sql.equalTo(USER_NAME, username), Sql.equalTo(USER_PASSWORD_HASH, verifiedHash))).execute();
	}
	
	public long countAdmins() throws SqlException {
		return this.database.from(USERS).select().where(Sql.equalTo(USER_ADMIN, true)).count();
	}
	
	/**
	 * Returns whether a user exists whose name differs from the given one only by case.<br>
	 */
	public boolean existsIgnoreCase(@NonNull String username) throws SqlException {
		return this.database.from(USERS).select().where(Sql.equalTo(Sql.lower(USER_NAME), username.toLowerCase(Locale.ROOT))).exists();
	}
	
	/**
	 * Deletes a user with its tokens, sessions, grants, group memberships, email address and two-factor settings and mail notifications.<br>
	 *
	 * @return The ids of the deleted tokens
	 */
	@NonNull
	public List<String> delete(@NonNull String username) throws SqlException {
		List<TokenEntity> tokens = this.database.from(TOKENS).select().where(Sql.equalTo(TOKEN_USERNAME, username)).fetch();
		this.database.inTransaction(transaction -> {
			for (TokenEntity token : tokens) {
				transaction.from(TOKEN_META).delete().where(Sql.equalTo(TOKEN_META_ID, token.id())).execute();
			}
			transaction.from(TOKENS).delete().where(Sql.equalTo(TOKEN_USERNAME, username)).execute();
			transaction.from(SESSIONS).delete().where(Sql.equalTo(SESSION_USERNAME, username)).execute();
			transaction.from(GRANTS).delete().where(SqlCondition.allOf(Sql.equalTo(GRANT_SUBJECT_TYPE, GrantEntity.USER), Sql.equalTo(GRANT_SUBJECT, username))).execute();
			transaction.from(GROUP_MEMBERS).delete().where(Sql.equalTo(MEMBER_USERNAME, username)).execute();
			transaction.from(MAIL_NOTIFICATIONS).delete().where(Sql.equalTo(NOTIFICATION_USERNAME, username)).execute();
			transaction.from(USER_SECURITY).delete().where(Sql.equalTo(SECURITY_USERNAME, username)).execute();
			for (TokenEntity token : tokens) {
				transaction.from(SESSIONS).delete().where(Sql.equalTo(SESSION_TOKEN_ID, token.id())).execute();
			}
			return transaction.from(USERS).delete().where(Sql.equalTo(USER_NAME, username)).execute();
		});
		return tokens.stream().map(TokenEntity::id).toList();
	}
	
	@NonNull
	public List<TokenEntity> listTokens(@Nullable String username) throws SqlException {
		var query = this.database.from(TOKENS).select();
		if (username != null) {
			query = query.where(Sql.equalTo(TOKEN_USERNAME, username));
		}
		return query.orderBy(TOKEN_CREATED_AT.ascending()).fetch();
	}
	
	@Nullable
	public TokenEntity getToken(@NonNull String id) throws SqlException {
		return this.database.from(TOKENS).select().where(Sql.equalTo(TOKEN_ID, id)).fetchOneOrNull();
	}
	
	@Nullable
	public TokenEntity findTokenBySecret(@NonNull String secret) throws SqlException {
		return this.database.from(TOKENS).select().where(Sql.equalTo(TOKEN_HASH, hashToken(secret))).fetchOneOrNull();
	}
	
	/**
	 * Creates a new token and returns the plain secret, the secret is not stored and can not be retrieved later.<br>
	 */
	@NonNull
	public CreatedToken createToken(@NonNull String username, @NonNull String name, @NonNull AccessLevel level, @Nullable Instant expiresAt) throws SqlException {
		return this.createToken(username, name, level, expiresAt, null, 0);
	}
	
	/**
	 * Creates a new token together with its {@link TokenMetaEntity settings} (ip allowlist and rate limit) atomically.<br>
	 */
	@NonNull
	public CreatedToken createToken(@NonNull String username, @NonNull String name, @NonNull AccessLevel level, @Nullable Instant expiresAt, @Nullable String allowedIps, long rateLimit) throws SqlException {
		String secret = "lat_" + PasswordHasher.randomSecret(32);
		TokenEntity token = new TokenEntity(UUID.randomUUID().toString(), username, name, hashToken(secret), level.name(), Instant.now(), expiresAt);
		TokenMetaEntity meta = new TokenMetaEntity(token.id(), allowedIps, Math.max(0, rateLimit), null, null);
		this.database.inTransaction(transaction -> {
			transaction.from(TOKENS).insert(token).execute();
			return transaction.from(TOKEN_META).insert(meta).execute();
		});
		return new CreatedToken(token, secret);
	}
	
	/**
	 * Deletes a token with its settings and the sessions it was exchanged for.<br>
	 */
	public int deleteToken(@NonNull String id) throws SqlException {
		return this.database.inTransaction(transaction -> {
			transaction.from(SESSIONS).delete().where(Sql.equalTo(SESSION_TOKEN_ID, id)).execute();
			transaction.from(TOKEN_META).delete().where(Sql.equalTo(TOKEN_META_ID, id)).execute();
			return transaction.from(TOKENS).delete().where(Sql.equalTo(TOKEN_ID, id)).execute();
		});
	}
	
	/**
	 * Deletes all tokens of a user.<br>
	 *
	 * @return The ids of the deleted tokens
	 */
	@NonNull
	public List<String> deleteTokens(@NonNull String username) throws SqlException {
		List<String> ids = this.listTokens(username).stream().map(TokenEntity::id).toList();
		for (String id : ids) {
			this.deleteToken(id);
		}
		return ids;
	}
	
	/**
	 * Deletes the token with the given secret.<br>
	 *
	 * @return The id of the deleted token, null if there is no such token
	 */
	@Nullable
	public String deleteTokenBySecret(@NonNull String secret) throws SqlException {
		TokenEntity token = this.findTokenBySecret(secret);
		if (token == null) {
			return null;
		}
		this.deleteToken(token.id());
		return token.id();
	}
	
	//region Email and two-factor settings
	
	/**
	 * Returns the email address and two-factor settings of the user, empty settings if none are stored.<br>
	 */
	@NonNull
	public UserSecurityEntity security(@NonNull String username) throws SqlException {
		UserSecurityEntity security = this.database.from(USER_SECURITY).select().where(Sql.equalTo(SECURITY_USERNAME, username)).fetchOneOrNull();
		return security == null ? UserSecurityEntity.empty(username) : security;
	}
	
	@NonNull
	public Map<String, UserSecurityEntity> allSecurity() throws SqlException {
		Map<String, UserSecurityEntity> result = new HashMap<>();
		for (UserSecurityEntity security : this.database.from(USER_SECURITY).select().fetch()) {
			result.put(security.username(), security);
		}
		return result;
	}
	
	/**
	 * Returns the settings of the user with the given (verified) email address, null if no user has it.<br>
	 */
	@Nullable
	public UserSecurityEntity findByEmail(@NonNull String email) throws SqlException {
		return this.database.from(USER_SECURITY).select().where(Sql.equalTo(SECURITY_EMAIL, email.strip().toLowerCase(Locale.ROOT))).fetchOneOrNull();
	}
	
	private void ensureSecurity(@NonNull String username) throws SqlException {
		if (!this.database.from(USER_SECURITY).select().where(Sql.equalTo(SECURITY_USERNAME, username)).exists()) {
			this.database.from(USER_SECURITY).insert(UserSecurityEntity.empty(username)).execute();
		}
	}
	
	/**
	 * Sets the verified email address of the user, null removes it.<br>
	 */
	public void setEmail(@NonNull String username, @Nullable String email) throws SqlException {
		this.ensureSecurity(username);
		this.database.from(USER_SECURITY).update().set(SECURITY_EMAIL, email == null ? null : email.strip().toLowerCase(Locale.ROOT))
			.where(Sql.equalTo(SECURITY_USERNAME, username)).execute();
	}
	
	/**
	 * Enables the authenticator app with the given encrypted secret, or disables it if the secret is null.<br>
	 */
	public void setTotp(@NonNull String username, @Nullable String encryptedSecret, long lastStep) throws SqlException {
		this.ensureSecurity(username);
		this.database.from(USER_SECURITY).update()
			.set(SECURITY_TOTP_SECRET, encryptedSecret)
			.set(SECURITY_TOTP_ENABLED, encryptedSecret != null)
			.set(SECURITY_TOTP_LAST_STEP, lastStep)
			.where(Sql.equalTo(SECURITY_USERNAME, username)).execute();
	}
	
	public void setEmailMfa(@NonNull String username, boolean enabled) throws SqlException {
		this.ensureSecurity(username);
		this.database.from(USER_SECURITY).update().set(SECURITY_EMAIL_MFA_ENABLED, enabled).where(Sql.equalTo(SECURITY_USERNAME, username)).execute();
	}
	
	/**
	 * Replaces the recovery codes of the user, null removes them.<br>
	 */
	public void setRecoveryCodes(@NonNull String username, @Nullable String hashes) throws SqlException {
		this.ensureSecurity(username);
		this.database.from(USER_SECURITY).update().set(SECURITY_RECOVERY_CODES, hashes).where(Sql.equalTo(SECURITY_USERNAME, username)).execute();
	}
	
	/**
	 * Records the time step of an accepted app code if it is still the newest one.<br>
	 *
	 * @return false if a concurrent request used a code of the same or a later step first
	 */
	public boolean advanceTotpStep(@NonNull String username, long expected, long step) throws SqlException {
		return this.database.from(USER_SECURITY).update().set(SECURITY_TOTP_LAST_STEP, step)
			.where(SqlCondition.allOf(Sql.equalTo(SECURITY_USERNAME, username), Sql.equalTo(SECURITY_TOTP_LAST_STEP, expected))).execute() == 1;
	}
	
	/**
	 * Replaces the recovery codes if they were not changed concurrently, used to consume a code exactly once.<br>
	 *
	 * @return false if a concurrent request changed the codes first
	 */
	public boolean replaceRecoveryCodes(@NonNull String username, @NonNull String expected, @NonNull String hashes) throws SqlException {
		return this.database.from(USER_SECURITY).update().set(SECURITY_RECOVERY_CODES, hashes)
			.where(SqlCondition.allOf(Sql.equalTo(SECURITY_USERNAME, username), Sql.equalTo(SECURITY_RECOVERY_CODES, expected))).execute() == 1;
	}
	
	/**
	 * Turns off every second factor of the user and removes the recovery codes, the email address is kept.<br>
	 */
	public void resetMfa(@NonNull String username) throws SqlException {
		this.ensureSecurity(username);
		this.database.from(USER_SECURITY).update()
			.set(SECURITY_TOTP_SECRET, (String) null)
			.set(SECURITY_TOTP_ENABLED, false)
			.set(SECURITY_EMAIL_MFA_ENABLED, false)
			.set(SECURITY_RECOVERY_CODES, (String) null)
			.where(Sql.equalTo(SECURITY_USERNAME, username)).execute();
	}
	//endregion
	
	//region Token metadata
	@Nullable
	public TokenMetaEntity getTokenMeta(@NonNull String id) throws SqlException {
		return this.database.from(TOKEN_META).select().where(Sql.equalTo(TOKEN_META_ID, id)).fetchOneOrNull();
	}
	
	@NonNull
	public Map<String, TokenMetaEntity> tokenMeta(@NonNull Collection<String> ids) throws SqlException {
		Map<String, TokenMetaEntity> result = new HashMap<>();
		for (String id : ids) {
			TokenMetaEntity meta = this.getTokenMeta(id);
			if (meta != null) {
				result.put(id, meta);
			}
		}
		return result;
	}
	
	/**
	 * Records that a token was used, replacing the previous usage row for the token.<br>
	 */
	public void recordTokenUsage(@NonNull String id, @NonNull Instant at, @Nullable String ip) throws SqlException {
		this.database.inTransaction(transaction -> {
			transaction.from(TOKEN_META).update().set(TOKEN_META_LAST_USED_AT, at).where(Sql.equalTo(TOKEN_META_ID, id)).execute();
			return transaction.from(TOKEN_META).update().set(TOKEN_META_LAST_USED_IP, ip).where(Sql.equalTo(TOKEN_META_ID, id)).execute();
		});
	}
	//endregion
	
	public int deleteExpiredSessions() throws SqlException {
		return this.database.from(SESSIONS).delete().where(Sql.before(SESSION_EXPIRES_AT, Instant.now())).execute();
	}
	
	/**
	 * Creates a full web ui session and returns the plain secret, only its hash is stored.<br>
	 */
	@NonNull
	public CreatedSession createSession(@NonNull String username, @NonNull Duration lifetime) throws SqlException {
		return this.createSession(username, Instant.now().plus(lifetime), null, null);
	}
	
	/**
	 * Creates a session and returns the plain secret, only its hash is stored.<br>
	 *
	 * @param level The maximum access level of a restricted session, null for a full session
	 * @param tokenId The token the session is exchanged for, the session ends when the token is revoked
	 */
	@NonNull
	public CreatedSession createSession(@NonNull String username, @NonNull Instant expiresAt, @Nullable AccessLevel level, @Nullable String tokenId) throws SqlException {
		String secret = SESSION_PREFIX + PasswordHasher.randomSecret(32);
		Instant now = Instant.now();
		SessionEntity session = new SessionEntity(UUID.randomUUID().toString(), username, hashToken(secret), now, expiresAt, level == null ? null : level.name(), tokenId);
		this.database.from(SESSIONS).insert(session).execute();
		return new CreatedSession(session, secret);
	}
	
	/**
	 * Creates a restricted session for the token flow of the OCI registry, which hands one out for every token request authenticated with a password.<br>
	 * A user keeps at most {@value #MAX_REGISTRY_SESSIONS} of them, the oldest are deleted, so a client that requests tokens in a loop can not fill the sessions table.
	 * A client whose session was deleted gets a 401 and requests a new token.<br>
	 */
	@NonNull
	public CreatedSession createRegistrySession(@NonNull String username, @NonNull Instant expiresAt) throws SqlException {
		CreatedSession created = this.createSession(username, expiresAt, AccessLevel.DELETE, null);
		SqlCondition registry = SqlCondition.allOf(Sql.equalTo(SESSION_USERNAME, username), Sql.equalTo(SESSION_LEVEL, AccessLevel.DELETE.name()), Sql.isNull(SESSION_TOKEN_ID));
		List<SessionEntity> sessions = this.database.from(SESSIONS).select().where(registry).orderBy(SESSION_CREATED_AT.descending(), SESSION_ID.ascending()).fetch();
		for (SessionEntity session : sessions.subList(Math.min(MAX_REGISTRY_SESSIONS, sessions.size()), sessions.size())) {
			this.database.from(SESSIONS).delete().where(Sql.equalTo(SESSION_ID, session.id())).execute();
		}
		return created;
	}
	
	@Nullable
	public SessionEntity findSessionBySecret(@NonNull String secret) throws SqlException {
		return this.database.from(SESSIONS).select().where(Sql.equalTo(SESSION_HASH, hashToken(secret))).fetchOneOrNull();
	}
	
	public int deleteSessionBySecret(@NonNull String secret) throws SqlException {
		return this.database.from(SESSIONS).delete().where(Sql.equalTo(SESSION_HASH, hashToken(secret))).execute();
	}
	
	/**
	 * Deletes all sessions of the user, except the session with the given secret (e.g. the session changing the password).<br>
	 */
	public int deleteSessions(@NonNull String username, @Nullable String keepSecret) throws SqlException {
		SqlCondition condition = Sql.equalTo(SESSION_USERNAME, username);
		if (keepSecret != null) {
			condition = SqlCondition.allOf(condition, Sql.equalTo(SESSION_HASH, hashToken(keepSecret)).not());
		}
		return this.database.from(SESSIONS).delete().where(condition).execute();
	}
	
	public record CreatedToken(@NonNull TokenEntity token, @NonNull String secret) {}
	
	public record CreatedSession(@NonNull SessionEntity session, @NonNull String secret) {}
}
