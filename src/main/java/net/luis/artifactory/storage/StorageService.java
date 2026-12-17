package net.luis.artifactory.storage;

import net.luis.artifactory.auth.CredentialCipher;
import net.luis.artifactory.database.Migrations;
import net.luis.artifactory.database.entity.StorageLocationEntity;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.util.Json;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Pattern;

import static net.luis.artifactory.database.Tables.*;

/**
 * The storage locations of the instance, created and changed by administrators through {@code /api/storage/locations}.<br>
 * The locations are kept in memory, resolving the backend of a blob never queries the locations table.
 * A backend is created on first use, so a remote location that can not be reached never fails the startup, only the requests that need its content.<br>
 * <p>
 *     Every location has a random marker id, written to the {@linkplain StorageBackend#MARKER_FILE marker file} in its root. The marker is checked before
 *     a location is used and again before every deletion: a location whose root holds no marker although it has blobs (e.g. an unmounted share)
 *     or the marker of another location (two locations reaching the same place, e.g. through a bind mount or two accounts of the same server)
 *     is unavailable, its reads and writes answer {@code 503} and nothing is deleted from it. A location without a marker gets one if it has no blobs
 *     yet or its root has the {@code blobs} directory, which takes over the locations that stored blobs before markers existed.
 * </p>
 */
public class StorageService implements BlobLocations, AutoCloseable {

	private static final Logger LOGGER = LoggerFactory.getLogger(StorageService.class);
	/**
	 * The fields of a stored configuration that hold secrets, they are stored encrypted.<br>
	 */
	private static final List<String> SECRET_FIELDS = List.of("privateKey", "passphrase", "password");
	public static final String DEFAULT_LOCATION = Migrations.DEFAULT_LOCATION;
	public static final String ACTIVE = "active";
	public static final String READ_ONLY = "read_only";
	public static final String DRAINING = "draining";
	/**
	 * The default and lowest minimum age of the temporary files an administrator clears, younger files may belong to uploads in progress.<br>
	 */
	public static final Setting<Long> TEMP_CLEAR_MIN_AGE = Setting.number("storage.temp.clear-min-age", "Storage", "Minimum age of cleared temporary files",
		"Clearing the temporary directory by hand only deletes files not modified for at least this long, younger files may belong to uploads in progress", 60L, 1, 7 * 24 * 60, "minutes");
	public static final Pattern NAME_PATTERN = Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");
	/**
	 * How long the free and total space of a location is cached, asking a remote server takes a round trip.<br>
	 */
	private static final Duration USAGE_TTL = Duration.ofMinutes(1);
	/**
	 * How long a check of the marker of a location is reused for reads and writes, a deletion always checks it again.<br>
	 * Reading a local file is cheap, a remote location takes a round trip.
	 * The backend of a local location reads its marker once more right before every write, so the cache never lets a write land on an unmounted share.<br>
	 */
	private static final Duration LOCAL_MARKER_TTL = Duration.ofSeconds(5);
	private static final Duration REMOTE_MARKER_TTL = Duration.ofMinutes(1);
	private final Map<String, MarkerCheck> markers = new ConcurrentHashMap<>();
	private final SqlDatabase database;
	private final Path storagePath;
	private final Function<SftpLocationConfig, StorageBackend> sftpBackends;
	private final CredentialCipher credentials;
	private final Map<String, StorageLocationEntity> locations = new ConcurrentHashMap<>();
	private final Map<String, StorageBackend> backends = new ConcurrentHashMap<>();
	private final Map<String, TestResult> tests = new ConcurrentHashMap<>();
	private final Map<String, CachedUsage> usages = new ConcurrentHashMap<>();

	/**
	 * @param storagePath The directory a local location without a path stores its blobs in, {@code ARTIFACTORY_STORAGE_PATH}
	 */
	public StorageService(@NonNull SqlDatabase database, @NonNull Path storagePath) {
		this(database, storagePath, SftpStorageBackend::new);
	}

	/**
	 * @param sftpBackends Creates the backend of an sftp location
	 */
	public StorageService(@NonNull SqlDatabase database, @NonNull Path storagePath, @NonNull Function<SftpLocationConfig, StorageBackend> sftpBackends) {
		this(database, storagePath, sftpBackends, CredentialCipher.plain());
	}

	/**
	 * @param credentials Encrypts the secrets of the configurations in the database, the configurations in memory are decrypted
	 */
	public StorageService(@NonNull SqlDatabase database, @NonNull Path storagePath, @NonNull Function<SftpLocationConfig, StorageBackend> sftpBackends, @NonNull CredentialCipher credentials) {
		this.credentials = Objects.requireNonNull(credentials, "Credential cipher must not be null");
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.storagePath = Objects.requireNonNull(storagePath, "Storage path must not be null").toAbsolutePath().normalize();
		this.sftpBackends = Objects.requireNonNull(sftpBackends, "Sftp backend factory must not be null");
	}

	/**
	 * Loads the locations, the default location is created if none exists and one location is made the write target if none is.<br>
	 *
	 * @throws IllegalStateException If two locations store to the same place
	 */
	public synchronized void load() throws SqlException {
		this.locations.clear();
		for (StorageLocationEntity stored : this.database.from(STORAGE_LOCATIONS).select().fetch()) {
			String config = this.openConfig(stored.config());
			// A configuration stored before its secrets were encrypted is encrypted now
			String sealed = this.sealConfig(stored.config());
			if (!sealed.equals(stored.config())) {
				this.database.from(STORAGE_LOCATIONS).update().set(LOCATION_CONFIG, sealed).where(Sql.equalTo(LOCATION_ID, stored.id())).execute();
			}
			this.locations.put(stored.id(), new StorageLocationEntity(stored.id(), stored.name(), stored.type(), config, stored.state(), stored.writeTarget(), stored.createdAt(),
				stored.createdBy(), stored.marker()));
		}
		if (this.locations.isEmpty()) {
			StorageLocationEntity location = new StorageLocationEntity(DEFAULT_LOCATION, DEFAULT_LOCATION, LocationConfig.LOCAL, "{}", ACTIVE, true, Instant.now(), null, UUID.randomUUID().toString());
			this.database.from(STORAGE_LOCATIONS).insert(location).execute();
			this.locations.put(location.id(), location);
		}
		for (StorageLocationEntity location : List.copyOf(this.locations.values())) {
			// A database of a development build may have locations without a marker id
			if (location.marker() == null || location.marker().isBlank()) {
				String marker = UUID.randomUUID().toString();
				this.database.from(STORAGE_LOCATIONS).update().set(LOCATION_MARKER, marker).where(Sql.equalTo(LOCATION_ID, location.id())).execute();
				this.locations.put(location.id(), new StorageLocationEntity(location.id(), location.name(), location.type(), location.config(), location.state(), location.writeTarget(),
					location.createdAt(), location.createdBy(), marker));
			}
		}
		this.requireDistinct();
		if (this.locations.values().stream().noneMatch(StorageLocationEntity::writeTarget)) {
			String target = this.locations.containsKey(DEFAULT_LOCATION) ? DEFAULT_LOCATION : this.list().getFirst().id();
			LOGGER.warn("No storage location is the write target, {} becomes the write target", this.name(target));
			this.setWriteTarget(target, false);
		}
	}
	
	/**
	 * Encrypts the secrets of every location again with the current pepper, after a restored backup replaced the pepper they were encrypted with.<br>
	 */
	public synchronized void resealCredentials() throws SqlException {
		for (StorageLocationEntity location : this.locations.values()) {
			this.database.from(STORAGE_LOCATIONS).update().set(LOCATION_CONFIG, this.sealConfig(location.config())).where(Sql.equalTo(LOCATION_ID, location.id())).execute();
		}
	}

	/**
	 * Encrypts the secrets of a configuration for the database, a configuration without unencrypted secrets is returned unchanged.<br>
	 */
	@NonNull
	private String sealConfig(@NonNull String json) {
		return this.transformSecrets(json, this.credentials::seal);
	}

	/**
	 * Decrypts the secrets of a configuration read from the database, a configuration without encrypted secrets is returned unchanged.<br>
	 */
	@NonNull
	private String openConfig(@NonNull String json) {
		return this.transformSecrets(json, this.credentials::open);
	}

	@NonNull
	private String transformSecrets(@NonNull String json, @NonNull Function<String, String> transform) {
		ObjectNode node;
		try {
			node = Json.parseObject(json);
		} catch (RuntimeException e) {
			// An invalid configuration is reported when the location is used, it has no secrets to transform
			return json;
		}
		boolean changed = false;
		for (String field : SECRET_FIELDS) {
			String value = Json.text(node, field);
			String transformed = transform.apply(value);
			if (!Objects.equals(value, transformed)) {
				node.put(field, transformed);
				changed = true;
			}
		}
		return changed ? Json.write(node) : json;
	}

	/**
	 * Checks the markers of the local locations, the default location of an existing installation gets its marker on the first start.<br>
	 * Remote locations are checked on first use, so an unreachable server never delays the startup.<br>
	 */
	public void checkLocalMarkers() {
		for (StorageLocationEntity location : this.list()) {
			if (LocationConfig.LOCAL.equals(location.type())) {
				MarkerCheck check = this.checkMarker(location.id());
				if (check.state() != MarkerState.VERIFIED) {
					LOGGER.warn("Storage location {} is unavailable: {}", location.name(), check.message());
				}
			}
		}
	}

	@NonNull
	private String writeTargetUnchecked() {
		return this.locations.values().stream().filter(StorageLocationEntity::writeTarget).map(StorageLocationEntity::id).findFirst().orElse(DEFAULT_LOCATION);
	}

	/**
	 * The parsed configuration of a location.<br>
	 *
	 * @throws IllegalArgumentException If the stored configuration is not valid
	 */
	@NonNull
	public LocationConfig config(@NonNull StorageLocationEntity location) {
		return LocationConfig.parse(location.type(), location.config());
	}

	/**
	 * The directory of a local location, null for a remote location.<br>
	 */
	@Nullable
	public Path localPath(@NonNull LocationConfig config) {
		return config instanceof LocalLocationConfig local ? local.effectivePath(this.storagePath) : null;
	}

	/**
	 * Creates the backend of a location.<br>
	 *
	 * @param marker The marker id of the location, a local backend reads its marker file again before every write, null for a backend that only checks a place
	 */
	@NonNull
	private StorageBackend create(@NonNull LocationConfig config, @Nullable String marker) {
		return switch (config) {
			case LocalLocationConfig local -> new LocalStorageBackend(local.effectivePath(this.storagePath), marker);
			case SftpLocationConfig sftp -> this.sftpBackends.apply(sftp);
		};
	}

	/**
	 * The backend of a location whose marker was checked recently, see {@link #requireMarker(String, boolean)}.<br>
	 *
	 * @throws StorageUnavailableException If the location is unknown, can not be reached or its root does not hold its marker
	 */
	@Override
	public @NonNull StorageBackend backend(@NonNull String location) throws IOException {
		this.requireMarker(location, false);
		return this.rawBackend(location);
	}
	
	@Override
	public void requireDeletable(@NonNull String location) throws IOException {
		this.requireMarker(location, true);
	}
	
	/**
	 * Fails unless the root of the location holds its marker.<br>
	 *
	 * @param fresh Whether the marker is read again instead of reusing a recent check, before deletions
	 * @throws StorageUnavailableException If the marker is missing, belongs to another location or can not be read
	 */
	public void requireMarker(@NonNull String location, boolean fresh) throws IOException {
		MarkerCheck check = this.markers.get(location);
		if (fresh || check == null || check.checkedAt().plus(this.markerTtl(location)).isBefore(Instant.now())) {
			check = this.checkMarker(location);
		}
		if (check.state() != MarkerState.VERIFIED) {
			throw new StorageUnavailableException("The storage location " + this.name(location) + " is unavailable: " + check.message());
		}
	}
	
	@NonNull
	private Duration markerTtl(@NonNull String location) {
		StorageLocationEntity entity = this.locations.get(location);
		return entity != null && LocationConfig.LOCAL.equals(entity.type()) ? LOCAL_MARKER_TTL : REMOTE_MARKER_TTL;
	}
	
	/**
	 * The last check of the marker of a location, null if it was not checked since the start or its configuration changed.<br>
	 */
	@Nullable
	public MarkerCheck lastMarkerCheck(@NonNull String location) {
		return this.markers.get(location);
	}
	
	/**
	 * Reads the marker of a location and keeps the result, a missing marker is written if the location has no blobs or its root has the {@code blobs} directory.<br>
	 */
	@NonNull
	public MarkerCheck checkMarker(@NonNull String location) {
		StorageLocationEntity entity = this.locations.get(location);
		if (entity == null) {
			return new MarkerCheck(MarkerState.UNREACHABLE, "Unknown storage location " + location, Instant.now());
		}
		MarkerCheck check;
		try {
			StorageBackend backend = this.rawBackend(location);
			String found = backend.readMarker();
			if (entity.marker().equals(found)) {
				check = new MarkerCheck(MarkerState.VERIFIED, "The root holds the marker of the location", Instant.now());
			} else if (found != null) {
				check = new MarkerCheck(MarkerState.FOREIGN, this.foreignMarker(found) + ", two locations reach the same place, nothing is read, written or deleted", Instant.now());
			} else if (this.isEmpty(location) || backend.hasLayout()) {
				backend.writeMarker(entity.marker());
				check = new MarkerCheck(MarkerState.VERIFIED, "The marker of the location was written", Instant.now());
				LOGGER.info("Wrote the marker of storage location {}", entity.name());
			} else {
				check = new MarkerCheck(MarkerState.MISSING, "The location holds blobs but its root has neither its marker " + StorageBackend.MARKER_FILE
					+ " nor the blobs directory, e.g. a share that is not mounted", Instant.now());
			}
		} catch (IOException | SqlException e) {
			check = new MarkerCheck(MarkerState.UNREACHABLE, Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()), Instant.now());
		}
		this.markers.put(location, check);
		return check;
	}
	
	/**
	 * Describes a marker that is not the one of the location.<br>
	 */
	@NonNull
	private String foreignMarker(@NonNull String marker) {
		for (StorageLocationEntity other : this.locations.values()) {
			if (marker.equals(other.marker())) {
				return "The root holds the marker of the storage location " + other.name();
			}
		}
		return "The root holds the marker " + marker + " of an unknown location, remove " + StorageBackend.MARKER_FILE + " if it was left by a deleted location";
	}
	
	private boolean isEmpty(@NonNull String location) throws SqlException {
		return this.blobUsage(location).blobs() == 0 && this.pendingDeletions(location) == 0;
	}
	
	private long pendingDeletions(@NonNull String location) throws SqlException {
		return this.database.from(BLOB_DELETIONS).select().where(Sql.equalTo(BLOB_DELETION_LOCATION, location)).count();
	}
	
	/**
	 * Fails unless the location can be activated: its marker must be its own, a write target or migration target also has to be reachable.<br>
	 *
	 * @param reachable Whether the location must be reachable, false only refuses a missing or foreign marker
	 * @throws IllegalArgumentException If the location can not be activated
	 */
	public void requireActivatable(@NonNull String location, boolean reachable) {
		MarkerCheck check = this.checkMarker(location);
		if (check.state() == MarkerState.VERIFIED || (!reachable && check.state() == MarkerState.UNREACHABLE)) {
			return;
		}
		throw new IllegalArgumentException("The storage location " + this.name(location) + " can not be activated: " + check.message());
	}
	
	/**
	 * The backend of a location without checking its marker, for the check itself.<br>
	 */
	@NonNull
	private StorageBackend rawBackend(@NonNull String location) throws IOException {
		StorageBackend backend = this.backends.get(location);
		if (backend != null) {
			return backend;
		}
		synchronized (this) {
			backend = this.backends.get(location);
			if (backend != null) {
				return backend;
			}
			StorageLocationEntity entity = this.locations.get(location);
			if (entity == null) {
				throw new StorageUnavailableException("Unknown storage location " + location);
			}
			try {
				backend = this.create(this.config(entity), entity.marker());
			} catch (IllegalArgumentException e) {
				throw new StorageUnavailableException("The configuration of storage location " + entity.name() + " is not valid: " + e.getMessage(), e);
			}
			this.backends.put(location, backend);
			return backend;
		}
	}

	@Override
	public @NonNull String writeTarget() {
		return this.writeTargetUnchecked();
	}

	@Override
	public @NonNull List<String> locations() {
		return this.list().stream().map(StorageLocationEntity::id).toList();
	}

	@Override
	public @NonNull String name(@NonNull String location) {
		StorageLocationEntity entity = this.locations.get(location);
		return entity == null ? location : entity.name();
	}

	/**
	 * All locations, the oldest first.<br>
	 */
	@NonNull
	public List<StorageLocationEntity> list() {
		return this.locations.values().stream().sorted(Comparator.comparing(StorageLocationEntity::createdAt).thenComparing(StorageLocationEntity::name)).toList();
	}

	@Nullable
	public StorageLocationEntity get(@NonNull String id) {
		return this.locations.get(id);
	}

	/**
	 * What a location stores to, two locations must never store to the same place, the sweep of one would delete the blobs of the other.<br>
	 */
	@NonNull
	private String identity(@NonNull LocationConfig config) {
		return switch (config) {
			case LocalLocationConfig local -> "local:" + realPath(local.effectivePath(this.storagePath));
			case SftpLocationConfig sftp -> "sftp:" + sftp.username() + "@" + sftp.host().toLowerCase(Locale.ROOT) + ":" + sftp.port() + "/" + sftp.baseDirectory();
		};
	}

	/**
	 * The directory with its symbolic links resolved, so a link to the directory of another location is detected, the normalized path if it does not exist.<br>
	 */
	@NonNull
	private static Path realPath(@NonNull Path path) {
		Path normalized = path.toAbsolutePath().normalize();
		try {
			return normalized.toRealPath();
		} catch (IOException e) {
			return normalized;
		}
	}
	
	/**
	 * Fails if two stored locations store to the same place, e.g. because {@code ARTIFACTORY_STORAGE_PATH} was changed to the path of another location.<br>
	 * Running with such locations would let the full sweep of one delete the blobs of the other, so the server does not start.<br>
	 */
	private void requireDistinct() {
		Map<String, StorageLocationEntity> identities = new HashMap<>();
		for (StorageLocationEntity location : this.list()) {
			String identity;
			try {
				identity = this.identity(this.config(location));
			} catch (IllegalArgumentException e) {
				continue;
			}
			StorageLocationEntity other = identities.putIfAbsent(identity, location);
			if (other != null) {
				throw new IllegalStateException("The storage locations " + other.name() + " and " + location.name() + " store to the same place (" + identity
					+ "), the full sweep of one would delete the blobs of the other. Change ARTIFACTORY_STORAGE_PATH back or the path of one of them in the table storage_locations");
			}
		}
	}
	
	private void requireUnique(@Nullable String id, @NonNull String name, @NonNull LocationConfig config) {
		String identity = this.identity(config);
		for (StorageLocationEntity other : this.locations.values()) {
			if (other.id().equals(id)) {
				continue;
			}
			if (other.name().equals(name)) {
				throw new IllegalArgumentException("A storage location named " + name + " exists already");
			}
			LocationConfig otherConfig;
			try {
				otherConfig = this.config(other);
			} catch (IllegalArgumentException e) {
				continue;
			}
			if (this.identity(otherConfig).equals(identity)) {
				throw new IllegalArgumentException("The storage location " + other.name() + " stores to the same place already");
			}
		}
	}

	@NonNull
	private static String validateName(@Nullable String name) {
		if (name == null || !NAME_PATTERN.matcher(name.strip()).matches()) {
			throw new IllegalArgumentException("The name must be 1 to 64 lowercase letters, digits, dots, dashes or underscores, starting with a letter or digit");
		}
		return name.strip();
	}

	/**
	 * Creates an active location, new blobs are written to it once it is made the write target.<br>
	 *
	 * @throws IllegalArgumentException If the name is invalid or taken or another location stores to the same place
	 */
	@NonNull
	public synchronized StorageLocationEntity create(@Nullable String name, @NonNull LocationConfig config, @Nullable String actor) throws SqlException {
		String validName = validateName(name);
		this.requireUnique(null, validName, config);
		String marker = UUID.randomUUID().toString();
		StorageBackend backend = this.create(config, marker);
		try {
			this.requireFreePlace(backend, null);
		} catch (IllegalArgumentException e) {
			backend.close();
			throw e;
		}
		StorageLocationEntity location = new StorageLocationEntity(UUID.randomUUID().toString(), validName, config.type(), Json.write(config.toJson()), ACTIVE, false, Instant.now(), actor,
			marker);
		this.database.from(STORAGE_LOCATIONS).insert(new StorageLocationEntity(location.id(), location.name(), location.type(), this.sealConfig(location.config()), location.state(),
			location.writeTarget(), location.createdAt(), location.createdBy(), location.marker())).execute();
		this.locations.put(location.id(), location);
		this.backends.put(location.id(), backend);
		this.checkMarker(location.id());
		return location;
	}

	/**
	 * Fails if the root of a new or moved location holds the marker of another location, the two would reach the same place.<br>
	 * A root that can not be reached is accepted, its marker is checked on first use.<br>
	 *
	 * @param own The marker of the location, null for a new location
	 */
	private void requireFreePlace(@NonNull StorageBackend backend, @Nullable String own) {
		String found;
		try {
			found = backend.readMarker();
		} catch (IOException e) {
			LOGGER.info("The marker of a storage location can not be read yet, it is checked on first use: {}", e.getMessage());
			return;
		}
		if (found != null && !found.equals(own)) {
			throw new IllegalArgumentException(this.foreignMarker(found) + ", a location must not reach the place of another one");
		}
	}
	
	/**
	 * Where a location stores its blobs, a location that holds blobs can not move, its blobs would stay behind.<br>
	 */
	@NonNull
	private String place(@NonNull LocationConfig config) {
		return switch (config) {
			case LocalLocationConfig local -> "local:" + local.effectivePath(this.storagePath).toAbsolutePath().normalize();
			case SftpLocationConfig sftp -> "sftp:" + sftp.username() + "@" + sftp.host().toLowerCase(Locale.ROOT) + "/" + sftp.baseDirectory();
		};
	}
	
	/**
	 * Changes the name, configuration or state of a location, null values are kept.<br>
	 * A changed configuration takes effect for the next operation, the content stored so far is not moved.<br>
	 *
	 * @param state {@value #ACTIVE} or {@value #READ_ONLY}, the state {@value #DRAINING} belongs to migrations
	 * @throws IllegalArgumentException If a value is invalid, the change is not allowed in the current state or the location would reach the place of another one
	 * @throws IllegalStateException If the path, host, user or base directory of a location that holds blobs changes, its blobs have to be migrated instead
	 */
	@NonNull
	public synchronized StorageLocationEntity update(@NonNull String id, @Nullable String name, @Nullable LocationConfig config, @Nullable String state) throws SqlException {
		StorageLocationEntity current = Objects.requireNonNull(this.locations.get(id), "Unknown storage location " + id);
		String newName = name == null ? current.name() : validateName(name);
		LocationConfig newConfig = config == null ? this.config(current) : config;
		if (config != null && !config.type().equals(current.type())) {
			throw new IllegalArgumentException("The type of a storage location can not be changed");
		}
		String newState = current.state();
		if (state != null && !state.equals(current.state())) {
			if (DRAINING.equals(current.state())) {
				throw new IllegalArgumentException("The location is draining, cancel its migration first");
			}
			if (!ACTIVE.equals(state) && !READ_ONLY.equals(state)) {
				throw new IllegalArgumentException("The state must be " + ACTIVE + " or " + READ_ONLY);
			}
			if (current.writeTarget() && !ACTIVE.equals(state)) {
				throw new IllegalArgumentException("The write target must be active, make another location the write target first");
			}
			newState = state;
		}
		this.requireUnique(id, newName, newConfig);
		StorageBackend moved = null;
		if (config != null && !this.place(config).equals(this.place(this.config(current)))) {
			if (!this.isEmpty(id)) {
				throw new IllegalStateException("The location holds blobs, its path, host, user or base directory can not change, create a new location and migrate the blobs to it instead");
			}
			moved = this.create(config, null);
			try {
				this.requireFreePlace(moved, current.marker());
			} finally {
				moved.close();
			}
		}
		if (ACTIVE.equals(newState) && !ACTIVE.equals(current.state()) && config == null) {
			this.requireActivatable(id, false);
		}
		StorageLocationEntity updated = new StorageLocationEntity(id, newName, current.type(), config == null ? current.config() : Json.write(newConfig.toJson()), newState,
			current.writeTarget(), current.createdAt(), current.createdBy(), current.marker());
		this.database.from(STORAGE_LOCATIONS).update()
			.set(LOCATION_NAME, updated.name())
			.set(LOCATION_CONFIG, this.sealConfig(updated.config()))
			.set(LOCATION_STATE, updated.state())
			.where(Sql.equalTo(LOCATION_ID, id))
			.execute();
		this.locations.put(id, updated);
		if (config != null) {
			this.closeBackend(id);
		}
		return updated;
	}

	/**
	 * Changes the state of a location, used by migrations to drain their source.<br>
	 */
	public synchronized void setState(@NonNull String id, @NonNull String state) throws SqlException {
		StorageLocationEntity current = this.locations.get(id);
		if (current == null || current.state().equals(state)) {
			return;
		}
		this.database.from(STORAGE_LOCATIONS).update().set(LOCATION_STATE, state).where(Sql.equalTo(LOCATION_ID, id)).execute();
		this.locations.put(id, current.withState(state));
	}

	/**
	 * Makes a location the write target, new blobs are written to it.<br>
	 *
	 * @throws IllegalArgumentException If the location is not active or its root does not hold its marker
	 */
	public synchronized void setWriteTarget(@NonNull String id) throws SqlException {
		this.setWriteTarget(id, true);
	}
	
	/**
	 * @param verify Whether the marker is checked, the fallback of the startup does not wait for a remote location
	 */
	private void setWriteTarget(@NonNull String id, boolean verify) throws SqlException {
		StorageLocationEntity target = Objects.requireNonNull(this.locations.get(id), "Unknown storage location " + id);
		if (!ACTIVE.equals(target.state())) {
			throw new IllegalArgumentException("Only an active location can be the write target, " + target.name() + " is " + target.state());
		}
		if (verify) {
			this.requireActivatable(id, true);
		}
		this.database.inTransaction(transaction -> {
			transaction.from(STORAGE_LOCATIONS).update().set(LOCATION_WRITE_TARGET, false).where(Sql.equalTo(LOCATION_WRITE_TARGET, true)).execute();
			transaction.from(STORAGE_LOCATIONS).update().set(LOCATION_WRITE_TARGET, true).where(Sql.equalTo(LOCATION_ID, id)).execute();
			return null;
		});
		for (StorageLocationEntity location : List.copyOf(this.locations.values())) {
			boolean writeTarget = location.id().equals(id);
			if (location.writeTarget() != writeTarget) {
				this.locations.put(location.id(), location.withWriteTarget(writeTarget));
			}
		}
	}

	/**
	 * Deletes a location that holds no blobs and no copies waiting for their deletion and is not the write target.<br>
	 *
	 * @throws IllegalArgumentException If the location is the write target or not empty
	 */
	public synchronized void delete(@NonNull String id) throws SqlException {
		StorageLocationEntity location = Objects.requireNonNull(this.locations.get(id), "Unknown storage location " + id);
		if (location.writeTarget()) {
			throw new IllegalArgumentException("The write target can not be deleted, make another location the write target first");
		}
		BlobUsage usage = this.blobUsage(id);
		if (usage.blobs() > 0) {
			throw new IllegalArgumentException("The location still holds " + usage.blobs() + " blobs, migrate them to another location first");
		}
		long pending = this.pendingDeletions(id);
		if (pending > 0) {
			throw new IllegalArgumentException("The location still holds " + pending + " copies of migrated blobs that are deleted once they are due, retry later");
		}
		// The marker is only removed while it is the own one, the marker of another location reached through the same place stays
		if (this.checkMarker(id).state() == MarkerState.VERIFIED) {
			try {
				this.rawBackend(id).deleteMarker();
			} catch (IOException e) {
				LOGGER.warn("Failed to delete the marker of storage location {}: {}", location.name(), e.getMessage());
			}
		}
		this.database.from(STORAGE_SWEEPS).delete().where(Sql.equalTo(SWEEP_LOCATION, id)).execute();
		this.database.from(STORAGE_LOCATIONS).delete().where(Sql.equalTo(LOCATION_ID, id)).execute();
		this.locations.remove(id);
		this.tests.remove(id);
		this.usages.remove(id);
		this.closeBackend(id);
	}

	private void closeBackend(@NonNull String id) {
		StorageBackend backend = this.backends.remove(id);
		this.usages.remove(id);
		this.markers.remove(id);
		if (backend != null) {
			backend.close();
		}
	}

	/**
	 * Tests every location one after the other, called once in the background after the start.<br>
	 * The results of tests are only kept in memory, without this every location would show as untested after a restart,
	 * and a remote location could not become the write target or the target of a migration until an administrator tested it again, its marker is only checked by a test.
	 *
	 * @return The results by location id
	 */
	@NonNull
	public Map<String, TestResult> testAll() {
		Map<String, TestResult> results = new LinkedHashMap<>();
		for (StorageLocationEntity location : this.list()) {
			TestResult result = this.test(location.id());
			if (!result.success()) {
				LOGGER.warn("The test of storage location {} failed: {}", location.name(), result.message());
			}
			results.put(location.id(), result);
		}
		return results;
	}

	/**
	 * Writes, reads back and deletes a probe file in a location and keeps the result as the health of the location.<br>
	 */
	@NonNull
	public TestResult test(@NonNull String id) {
		long start = System.nanoTime();
		TestResult result;
		try {
			this.requireMarker(id, true);
			this.rawBackend(id).test();
			result = new TestResult(true, "The probe file was written, read back and deleted", Instant.now(), (System.nanoTime() - start) / 1_000_000);
		} catch (Exception e) {
			result = new TestResult(false, Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()), Instant.now(), (System.nanoTime() - start) / 1_000_000);
		}
		this.tests.put(id, result);
		this.usages.remove(id);
		return result;
	}

	/**
	 * The result of the last test of a location since the start, null if it was not tested.<br>
	 */
	@Nullable
	public TestResult lastTest(@NonNull String id) {
		return this.tests.get(id);
	}

	/**
	 * The free and total space of a location, cached for a minute.<br>
	 *
	 * @return The usage, null if the location can not tell or can not be reached
	 */
	@Nullable
	public StorageUsage usage(@NonNull String id) {
		CachedUsage cached = this.usages.get(id);
		if (cached != null && cached.until().isAfter(Instant.now())) {
			return cached.usage();
		}
		StorageUsage usage = null;
		try {
			usage = this.rawBackend(id).usage();
		} catch (Exception e) {
			LOGGER.debug("Failed to read the usage of storage location {}", this.name(id), e);
		}
		this.usages.put(id, new CachedUsage(usage, Instant.now().plus(USAGE_TTL)));
		return usage;
	}

	/**
	 * The number and size of the blobs of a location.<br>
	 */
	@NonNull
	public BlobUsage blobUsage(@NonNull String id) throws SqlException {
		var row = this.database.from(BLOBS).select(Sql.count(BLOB_SHA256, false), Sql.sum(BLOB_SIZE)).where(Sql.equalTo(BLOB_LOCATION, id)).fetchOneOrNull();
		if (row == null) {
			return new BlobUsage(0, 0);
		}
		return new BlobUsage(row.first() == null ? 0 : row.first(), row.second() == null ? 0 : row.second());
	}

	/**
	 * The number and size of the blobs of every location that holds blobs.<br>
	 */
	@NonNull
	public Map<String, BlobUsage> blobUsage() throws SqlException {
		Map<String, BlobUsage> result = new HashMap<>();
		for (var row : this.database.from(BLOBS).select(BLOB_LOCATION, Sql.count(BLOB_SHA256, false), Sql.sum(BLOB_SIZE)).groupBy(BLOB_LOCATION).fetch()) {
			result.put(row.first(), new BlobUsage(row.second() == null ? 0 : row.second(), row.third() == null ? 0 : row.third()));
		}
		return result;
	}

	@Override
	public void close() {
		for (String id : List.copyOf(this.backends.keySet())) {
			this.closeBackend(id);
		}
	}

	/**
	 * The result of a test of a location.<br>
	 *
	 * @param success Whether the probe file was written, read back and deleted
	 * @param message What happened, the error if the test failed
	 * @param testedAt When the test ran
	 * @param durationMillis How long the test took
	 */
	public record TestResult(boolean success, @NonNull String message, @NonNull Instant testedAt, long durationMillis) {}

	/**
	 * @param blobs The number of blobs
	 * @param bytes The size of the blobs
	 */
	public record BlobUsage(long blobs, long bytes) {}

	/**
	 * The state of the marker of a location.<br>
	 */
	public enum MarkerState {
		
		/**
		 * The root holds the marker of the location.<br>
		 */
		VERIFIED,
		/**
		 * The location holds blobs but its root has no marker, e.g. an unmounted share.<br>
		 */
		MISSING,
		/**
		 * The root holds the marker of another location.<br>
		 */
		FOREIGN,
		/**
		 * The marker could not be read.<br>
		 */
		UNREACHABLE;
		
		/**
		 * The name in the api, e.g. {@code verified}.<br>
		 */
		@NonNull
		public String id() {
			return this.name().toLowerCase(Locale.ROOT);
		}
	}
	
	/**
	 * A check of the marker of a location.<br>
	 *
	 * @param message What was found, why the location is unavailable otherwise
	 */
	public record MarkerCheck(@NonNull MarkerState state, @NonNull String message, @NonNull Instant checkedAt) {}
	
	private record CachedUsage(@Nullable StorageUsage usage, @NonNull Instant until) {}
}
