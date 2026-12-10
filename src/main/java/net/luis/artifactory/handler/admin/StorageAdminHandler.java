package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.database.entity.StorageLocationEntity;
import net.luis.artifactory.database.entity.StorageMigrationEntity;
import net.luis.artifactory.database.entity.StorageSweepEntity;
import net.luis.artifactory.dto.request.HostKeyRequest;
import net.luis.artifactory.dto.request.StorageLocationRequest;
import net.luis.artifactory.dto.request.StorageMigrationRequest;
import net.luis.artifactory.dto.response.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.AuditService;
import net.luis.artifactory.storage.*;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.util.*;

/**
 * Storage locations, migrations of blobs between them and the temporary directory (administrators only).<br>
 */
public class StorageAdminHandler {

	/**
	 * The largest minimum age of cleared temporary files, a year, a larger value would overflow the threshold.<br>
	 */
	private static final long MAX_CLEAR_MIN_AGE_MINUTES = 365L * 24 * 60;
	private final Services services;

	public StorageAdminHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}

	@Nullable
	private static String present(@Nullable String value) {
		return value == null || value.isEmpty() ? null : value;
	}

	/**
	 * Builds the configuration of a new location from a request.<br>
	 *
	 * @throws IllegalArgumentException If the type is unknown or a value is invalid
	 */
	@NonNull
	static LocationConfig newConfig(@NonNull StorageLocationRequest request) {
		String type = request.type() == null ? "" : request.type().strip();
		return switch (type) {
			case LocationConfig.LOCAL -> LocalLocationConfig.builder().path(request.path()).build();
			case LocationConfig.SFTP -> {
				SftpLocationConfig.Builder builder = SftpLocationConfig.builder()
					.host(request.host())
					.username(request.username())
					.baseDirectory(request.baseDirectory())
					.privateKeyPath(request.privateKeyPath())
					.privateKey(request.privateKey())
					.passphrase(request.passphrase())
					.password(request.password())
					.hostKeyFingerprint(request.hostKeyFingerprint());
				if (request.port() != null) {
					builder.port(request.port());
				}
				yield builder.build();
			}
			default -> throw new IllegalArgumentException("The type must be " + LocationConfig.LOCAL + " or " + LocationConfig.SFTP);
		};
	}

	/**
	 * Applies the changes of a request to the configuration of a location, the secrets are write only and an empty secret keeps the stored one.<br>
	 *
	 * @return The changed configuration, null if the request changes none of its fields
	 * @throws IllegalArgumentException If a value is invalid
	 */
	@Nullable
	static LocationConfig changedConfig(@NonNull LocationConfig current, @NonNull StorageLocationRequest request) {
		return switch (current) {
			case LocalLocationConfig _ -> request.path() == null ? null : LocalLocationConfig.builder().path(request.path()).build();
			case SftpLocationConfig sftp -> {
				boolean changed = false;
				SftpLocationConfig.Builder builder = sftp.toBuilder();
				if (request.host() != null) {
					builder.host(request.host());
					changed = true;
				}
				if (request.port() != null) {
					builder.port(request.port());
					changed = true;
				}
				if (request.username() != null) {
					builder.username(request.username());
					changed = true;
				}
				if (request.baseDirectory() != null) {
					builder.baseDirectory(request.baseDirectory());
					changed = true;
				}
				if (request.hostKeyFingerprint() != null) {
					builder.hostKeyFingerprint(request.hostKeyFingerprint());
					changed = true;
				}
				if (Boolean.TRUE.equals(request.clearPrivateKey())) {
					builder.privateKeyPath(null).privateKey(null).passphrase(null);
					changed = true;
				}
				// A new key replaces the other key source and the passphrase of the old key
				if (present(request.privateKeyPath()) != null) {
					builder.privateKeyPath(request.privateKeyPath()).privateKey(null).passphrase(present(request.passphrase()));
					changed = true;
				} else if (present(request.privateKey()) != null) {
					builder.privateKey(request.privateKey()).privateKeyPath(null).passphrase(present(request.passphrase()));
					changed = true;
				} else if (present(request.passphrase()) != null) {
					builder.passphrase(request.passphrase());
					changed = true;
				}
				if (Boolean.TRUE.equals(request.clearPassword())) {
					builder.password(null);
					changed = true;
				} else if (present(request.password()) != null) {
					builder.password(request.password());
					changed = true;
				}
				yield changed ? builder.build() : null;
			}
		};
	}

	/**
	 * The fields of a request that changed, for the audit log, secrets are named but never written.<br>
	 */
	@NonNull
	private static String describe(@NonNull StorageLocationRequest request) {
		List<String> fields = new ArrayList<>();
		addIf(fields, request.name() != null, "name=" + request.name());
		addIf(fields, request.state() != null, "state=" + request.state());
		addIf(fields, request.path() != null, "path=" + request.path());
		addIf(fields, request.host() != null, "host=" + request.host());
		addIf(fields, request.port() != null, "port=" + request.port());
		addIf(fields, request.username() != null, "username=" + request.username());
		addIf(fields, request.baseDirectory() != null, "baseDirectory=" + request.baseDirectory());
		addIf(fields, request.hostKeyFingerprint() != null, "hostKeyFingerprint=" + request.hostKeyFingerprint());
		addIf(fields, present(request.privateKeyPath()) != null, "privateKeyPath=" + request.privateKeyPath());
		addIf(fields, present(request.privateKey()) != null, "privateKey");
		addIf(fields, present(request.passphrase()) != null, "passphrase");
		addIf(fields, present(request.password()) != null, "password");
		addIf(fields, Boolean.TRUE.equals(request.clearPassword()), "password removed");
		addIf(fields, Boolean.TRUE.equals(request.clearPrivateKey()), "private key removed");
		return String.join(", ", fields);
	}

	private static void addIf(@NonNull List<String> fields, boolean condition, @NonNull String field) {
		if (condition) {
			fields.add(field);
		}
	}

	@NonNull
	private String ip(@NonNull Context ctx) {
		return Requests.clientIp(ctx, this.services.config());
	}

	@NonNull
	private StorageLocationEntity requireLocation(@NonNull Context ctx) {
		StorageLocationEntity location = this.services.storage().get(ctx.pathParam("id"));
		if (location == null) {
			throw HttpError.notFound("No such storage location: " + ctx.pathParam("id"));
		}
		return location;
	}

	@NonNull
	private StorageMigrationEntity requireMigration(@NonNull Context ctx) throws SqlException {
		StorageMigrationEntity migration = this.services.storageMigrations().get(ctx.pathParam("id"));
		if (migration == null) {
			throw HttpError.notFound("No such storage migration: " + ctx.pathParam("id"));
		}
		return migration;
	}

	/**
	 * @param usage The blobs of the location, null to read them
	 * @param sweeps The full sweeps of all locations by location id, null to read the one of the location
	 */
	@NonNull
	private StorageLocationResponse response(@NonNull StorageLocationEntity location, StorageService.@Nullable BlobUsage usage, @Nullable Map<String, StorageSweepEntity> sweeps) throws SqlException {
		StorageService storage = this.services.storage();
		StorageLocationConfigResponse config;
		try {
			LocationConfig parsed = storage.config(location);
			config = StorageLocationConfigResponse.of(parsed, storage.localPath(parsed));
		} catch (IllegalArgumentException e) {
			config = StorageLocationConfigResponse.invalid(Objects.requireNonNullElse(e.getMessage(), "invalid configuration"));
		}
		StorageService.BlobUsage blobs = usage == null ? storage.blobUsage(location.id()) : usage;
		StorageUsage space = storage.usage(location.id());
		StorageService.TestResult test = storage.lastTest(location.id());
		StorageMigrationEntity migration = this.services.storageMigrations().active(location.id());
		StorageService.MarkerCheck marker = storage.lastMarkerCheck(location.id());
		StorageSweepEntity fullSweep = sweeps == null ? this.services.storageSweeps().get(location.id()) : sweeps.get(location.id());
		return new StorageLocationResponse(location.id(), location.name(), location.type(), location.state(), location.writeTarget(), config, blobs.blobs(), blobs.bytes(),
			space == null ? null : space.freeBytes(), space == null ? null : space.totalBytes(), test == null ? null : StorageTestResponse.of(test),
			marker == null ? null : marker.state().id(), marker == null ? null : marker.message(), migration == null ? null : migration.id(),
			fullSweep == null ? null : StorageSweepResponse.of(fullSweep), location.createdAt(), location.createdBy());
	}

	@NonNull
	private StorageLocationResponse response(@NonNull String id) throws SqlException {
		return this.response(Objects.requireNonNull(this.services.storage().get(id)), null, null);
	}

	@NonNull
	private StorageMigrationResponse response(@NonNull StorageMigrationEntity migration) {
		StorageService storage = this.services.storage();
		Long rate = StorageMigrationService.RUNNING.equals(migration.state()) ? this.services.storageMigrations().bytesPerSecond(migration.id()) : null;
		return StorageMigrationResponse.of(migration, storage.name(migration.source()), storage.name(migration.target()), rate);
	}

	@OpenApi(
		summary = "List the storage locations with their usage and health (admin)",
		operationId = "listStorageLocations",
		path = "/api/storage/locations",
		methods = HttpMethod.GET,
		tags = "Storage",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageLocationResponse[].class))
	)
	public void list(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		Map<String, StorageService.BlobUsage> usage = this.services.storage().blobUsage();
		Map<String, StorageSweepEntity> sweeps = this.services.storageSweeps().list();
		List<StorageLocationResponse> result = new ArrayList<>();
		for (StorageLocationEntity location : this.services.storage().list()) {
			result.add(this.response(location, usage.getOrDefault(location.id(), new StorageService.BlobUsage(0, 0)), sweeps));
		}
		ctx.json(result);
	}

	@OpenApi(
		summary = "Get a storage location (admin)",
		operationId = "getStorageLocation",
		path = "/api/storage/locations/{id}",
		methods = HttpMethod.GET,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageLocationResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void get(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		ctx.json(this.response(this.requireLocation(ctx), null, null));
	}

	@OpenApi(
		summary = "Create a storage location (admin)",
		description = "Types: local (an absolute directory, also for mounted network shares) and sftp (host key pinning is mandatory, fetch the fingerprint with POST /api/storage/locations/host-key). "
			+ "A new location is active but no write target, secrets are never returned",
		operationId = "createStorageLocation",
		path = "/api/storage/locations",
		methods = HttpMethod.POST,
		tags = "Storage",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = StorageLocationRequest.class)),
		responses = {
			@OpenApiResponse(status = "201", content = @OpenApiContent(from = StorageLocationResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void create(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		StorageLocationRequest request = ctx.bodyAsClass(StorageLocationRequest.class);
		StorageLocationEntity location;
		try {
			location = this.services.storage().create(request.name(), newConfig(request), principal.username());
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest(Objects.requireNonNullElse(e.getMessage(), "Invalid storage location"));
		}
		this.services.audit().record(principal.username(), AuditService.STORAGE_LOCATION_CREATE, null, location.name(), this.ip(ctx), location.type() + ": " + describe(request));
		ctx.status(201).json(this.response(location.id()));
	}

	@OpenApi(
		summary = "Change the name, configuration or state of a storage location (admin)",
		description = "Omitted fields are kept, an empty secret keeps the stored one. The state can be active or read_only, the target of a migration stays active. "
			+ "The path, host, user and base directory of a location that holds blobs can not change (409), create a new location and migrate the blobs instead",
		operationId = "updateStorageLocation",
		path = "/api/storage/locations/{id}",
		methods = HttpMethod.PATCH,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = StorageLocationRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageLocationResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void update(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		StorageLocationEntity location = this.requireLocation(ctx);
		StorageLocationRequest request = ctx.bodyAsClass(StorageLocationRequest.class);
		try {
			if (request.type() != null && !request.type().strip().equals(location.type())) {
				throw new IllegalArgumentException("The type of a storage location can not be changed");
			}
			if (request.state() != null && !StorageService.ACTIVE.equals(request.state())) {
				StorageMigrationEntity migration = this.services.storageMigrations().active(location.id());
				if (migration != null && migration.target().equals(location.id())) {
					throw HttpError.conflict("The location is the target of the " + migration.state() + " migration " + migration.id() + ", it has to stay active");
				}
			}
			LocationConfig config = changedConfig(this.services.storage().config(location), request);
			this.services.storage().update(location.id(), request.name(), config, request.state());
		} catch (IllegalStateException e) {
			throw HttpError.conflict(Objects.requireNonNullElse(e.getMessage(), "The location can not be changed"));
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest(Objects.requireNonNullElse(e.getMessage(), "Invalid storage location"));
		}
		this.services.audit().record(principal.username(), AuditService.STORAGE_LOCATION_UPDATE, null, location.name(), this.ip(ctx), describe(request));
		ctx.json(this.response(location.id()));
	}

	@OpenApi(
		summary = "Delete an empty storage location that is not the write target (admin)",
		operationId = "deleteStorageLocation",
		path = "/api/storage/locations/{id}",
		methods = HttpMethod.DELETE,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "204"),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void delete(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		StorageLocationEntity location = this.requireLocation(ctx);
		StorageMigrationEntity migration = this.services.storageMigrations().active(location.id());
		if (migration != null) {
			throw HttpError.conflict("The location is used by the " + migration.state() + " migration " + migration.id());
		}
		try {
			this.services.storage().delete(location.id());
		} catch (IllegalArgumentException e) {
			throw HttpError.conflict(Objects.requireNonNullElse(e.getMessage(), "The location can not be deleted"));
		}
		this.services.audit().record(principal.username(), AuditService.STORAGE_LOCATION_DELETE, null, location.name(), this.ip(ctx), null);
		ctx.status(204);
	}

	@OpenApi(
		summary = "Test a storage location by writing, reading back and deleting a probe file (admin)",
		description = "The result is kept as the health of the location until the next test or restart",
		operationId = "testStorageLocation",
		path = "/api/storage/locations/{id}/test",
		methods = HttpMethod.POST,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageTestResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void test(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		StorageLocationEntity location = this.requireLocation(ctx);
		ctx.json(StorageTestResponse.of(this.services.storage().test(location.id())));
	}

	@OpenApi(
		summary = "Make a storage location the write target, new blobs are written to it (admin)",
		operationId = "setStorageWriteTarget",
		path = "/api/storage/locations/{id}/write-target",
		methods = HttpMethod.POST,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageLocationResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void writeTarget(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		StorageLocationEntity location = this.requireLocation(ctx);
		try {
			this.services.storage().setWriteTarget(location.id());
		} catch (IllegalArgumentException e) {
			throw HttpError.conflict(Objects.requireNonNullElse(e.getMessage(), "The location can not be the write target"));
		}
		this.services.audit().record(principal.username(), AuditService.STORAGE_WRITE_TARGET, null, location.name(), this.ip(ctx), null);
		ctx.json(this.response(location.id()));
	}

	@OpenApi(
		summary = "Start a full sweep of a storage location now (admin)",
		description = "The full sweep lists the location one prefix directory at a time to delete stray copies, content without a record and leftover temporary files of uploads "
			+ "and to count missing blobs. It runs in the job storage-sweep, which is started right away, a sweep that does not finish in one run continues in the next one. "
			+ "A sweep in progress simply continues, an unreachable location is named in the summary of the job",
		operationId = "sweepStorageLocation",
		path = "/api/storage/locations/{id}/sweep",
		methods = HttpMethod.POST,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "202", content = @OpenApiContent(from = StorageLocationResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void sweep(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		StorageLocationEntity location = this.requireLocation(ctx);
		this.services.storageSweeps().request(location.id());
		// A run of the job that is going on already, or the next scheduled one, picks the request up if this one can not start
		boolean started = this.services.scheduler().runNow(StorageSweepService.JOB, principal.username());
		this.services.audit().record(principal.username(), AuditService.STORAGE_SWEEP, null, location.name(), this.ip(ctx), started ? "started" : "queued for the next run");
		ctx.status(202).json(this.response(location.id()));
	}

	@OpenApi(
		summary = "Fetch the ssh host key of a server to pin it in an sftp location (admin)",
		description = "Connects without logging in and returns the key the server presents, compare its fingerprint with the one of the provider before storing it",
		operationId = "fetchStorageHostKey",
		path = "/api/storage/locations/host-key",
		methods = HttpMethod.POST,
		tags = "Storage",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = HostKeyRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = HostKeyResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "502", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void hostKey(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		HostKeyRequest request = ctx.bodyAsClass(HostKeyRequest.class);
		int port = request.port() == null ? SftpLocationConfig.DEFAULT_PORT : request.port();
		String host;
		try {
			host = SftpLocationConfig.validateHost(request.host());
			SftpLocationConfig.validatePort(port);
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest(Objects.requireNonNullElse(e.getMessage(), "Invalid host"));
		}
		try {
			SftpStorageBackend.HostKey key = SftpStorageBackend.fetchHostKey(host, port, SftpStorageBackend.DEFAULT_TIMEOUT);
			ctx.json(new HostKeyResponse(host, port, key.type(), key.fingerprint()));
		} catch (StorageUnavailableException e) {
			throw HttpError.of(502, Objects.requireNonNullElse(e.getMessage(), "The server can not be reached"));
		}
	}

	@OpenApi(
		summary = "List the storage migrations, the newest first (admin)",
		operationId = "listStorageMigrations",
		path = "/api/storage/migrations",
		methods = HttpMethod.GET,
		tags = "Storage",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageMigrationResponse[].class))
	)
	public void migrations(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		ctx.json(this.services.storageMigrations().list().stream().map(this::response).toList());
	}

	@OpenApi(
		summary = "Get a storage migration (admin)",
		operationId = "getStorageMigration",
		path = "/api/storage/migrations/{id}",
		methods = HttpMethod.GET,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageMigrationResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void migration(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		ctx.json(this.response(this.requireMigration(ctx)));
	}

	@OpenApi(
		summary = "Start moving all blobs of a storage location to another one in the background (admin)",
		description = "The source becomes draining (readable, no new blobs), a source that is the write target hands that over to the target. "
			+ "Source copies are always deleted after the orphan grace period, a reader may have opened them just before, backups are made with external tools",
		operationId = "startStorageMigration",
		path = "/api/storage/migrations",
		methods = HttpMethod.POST,
		tags = "Storage",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = StorageMigrationRequest.class)),
		responses = {
			@OpenApiResponse(status = "201", content = @OpenApiContent(from = StorageMigrationResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void startMigration(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		StorageMigrationRequest body = ctx.bodyAsClass(StorageMigrationRequest.class);
		MigrationRequest request;
		try {
			MigrationRequest.Builder builder = MigrationRequest.builder().source(body.source()).target(body.target());
			if (body.verify() != null) {
				builder.verify(body.verify());
			}
			request = builder.build();
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest(Objects.requireNonNullElse(e.getMessage(), "Invalid migration"));
		}
		if (this.services.storage().get(request.source()) == null || this.services.storage().get(request.target()) == null) {
			throw HttpError.badRequest("Unknown storage location " + (this.services.storage().get(request.source()) == null ? request.source() : request.target()));
		}
		StorageMigrationEntity migration;
		try {
			migration = this.services.storageMigrations().start(request, principal.username());
		} catch (IllegalArgumentException e) {
			throw HttpError.conflict(Objects.requireNonNullElse(e.getMessage(), "The migration can not be started"));
		}
		this.services.audit().record(principal.username(), AuditService.STORAGE_MIGRATION_START, null, migration.id(), this.ip(ctx),
			this.services.storage().name(request.source()) + " -> " + this.services.storage().name(request.target()) + ", verify=" + request.verify());
		ctx.status(201).json(this.response(Objects.requireNonNull(this.services.storageMigrations().get(migration.id()))));
	}

	@NonNull
	private StorageMigrationEntity control(@NonNull Context ctx, @NonNull String action) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		StorageMigrationEntity migration = this.requireMigration(ctx);
		StorageMigrationEntity changed;
		try {
			changed = switch (action) {
				case AuditService.STORAGE_MIGRATION_PAUSE -> this.services.storageMigrations().pause(migration.id());
				case AuditService.STORAGE_MIGRATION_RESUME -> this.services.storageMigrations().resume(migration.id());
				default -> this.services.storageMigrations().cancel(migration.id());
			};
		} catch (IllegalArgumentException e) {
			throw HttpError.conflict(Objects.requireNonNullElse(e.getMessage(), "The migration can not be changed"));
		}
		this.services.audit().record(principal.username(), action, null, migration.id(), this.ip(ctx), null);
		return changed;
	}

	@OpenApi(
		summary = "Pause a storage migration after the blobs in progress (admin)",
		operationId = "pauseStorageMigration",
		path = "/api/storage/migrations/{id}/pause",
		methods = HttpMethod.POST,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageMigrationResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void pauseMigration(@NonNull Context ctx) throws Exception {
		ctx.json(this.response(this.control(ctx, AuditService.STORAGE_MIGRATION_PAUSE)));
	}

	@OpenApi(
		summary = "Resume a paused storage migration (admin)",
		operationId = "resumeStorageMigration",
		path = "/api/storage/migrations/{id}/resume",
		methods = HttpMethod.POST,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageMigrationResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void resumeMigration(@NonNull Context ctx) throws Exception {
		ctx.json(this.response(this.control(ctx, AuditService.STORAGE_MIGRATION_RESUME)));
	}

	@OpenApi(
		summary = "Cancel a storage migration, the blobs moved so far stay in the target (admin)",
		operationId = "cancelStorageMigration",
		path = "/api/storage/migrations/{id}/cancel",
		methods = HttpMethod.POST,
		tags = "Storage",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = StorageMigrationResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void cancelMigration(@NonNull Context ctx) throws Exception {
		ctx.json(this.response(this.control(ctx, AuditService.STORAGE_MIGRATION_CANCEL)));
	}

	private long clearMinAge() {
		return Objects.requireNonNullElse(this.services.settings().get(StorageService.TEMP_CLEAR_MIN_AGE), 60L);
	}

	@OpenApi(
		summary = "Show the number, size and age of the files in the temporary directory (admin)",
		operationId = "getTemporaryFiles",
		path = "/api/storage/temp",
		methods = HttpMethod.GET,
		tags = "Storage",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = TemporaryFilesResponse.class))
	)
	public void temporaryFiles(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		TemporaryFiles files;
		try {
			files = this.services.artifacts().blobStore().temporaryFiles();
		} catch (IOException e) {
			throw HttpError.of(500, "Failed to list the temporary directory: " + e.getMessage());
		}
		ctx.json(new TemporaryFilesResponse(files.directory().toString(), files.files(), files.bytes(), files.oldest(), files.retained(), this.clearMinAge()));
	}

	@OpenApi(
		summary = "Delete the temporary files older than a minimum age (admin)",
		description = "Files of uploads in progress are kept: files modified within the minimum age and files of open OCI upload sessions",
		operationId = "clearTemporaryFiles",
		path = "/api/storage/temp/clear",
		methods = HttpMethod.POST,
		tags = "Storage",
		queryParams = @OpenApiParam(name = "minAgeMinutes", type = Long.class, description = "Minimum age in minutes, defaults to and must not be below the setting storage.temp.clear-min-age, at most a year"),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = TemporaryFilesClearResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void clearTemporaryFiles(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		long minimum = this.clearMinAge();
		long minAge = minimum;
		String parameter = ctx.queryParam("minAgeMinutes");
		if (parameter != null && !parameter.isBlank()) {
			try {
				minAge = Long.parseLong(parameter.strip());
			} catch (NumberFormatException e) {
				throw HttpError.badRequest("minAgeMinutes must be a whole number");
			}
			if (minAge < minimum) {
				throw HttpError.badRequest("minAgeMinutes must be at least " + minimum + " (setting " + StorageService.TEMP_CLEAR_MIN_AGE.key() + ")");
			}
			if (minAge > MAX_CLEAR_MIN_AGE_MINUTES) {
				throw HttpError.badRequest("minAgeMinutes must be at most " + MAX_CLEAR_MIN_AGE_MINUTES + " (a year)");
			}
		}
		TemporaryFiles.Cleared cleared = this.services.artifacts().blobStore().clearTemporaryFiles(Duration.ofMinutes(minAge));
		this.services.audit().record(principal.username(), AuditService.STORAGE_TEMP_CLEAR, null, null, this.ip(ctx),
			"Deleted " + cleared.deletedFiles() + " files (" + cleared.deletedBytes() + " bytes) older than " + minAge + " minutes");
		ctx.json(new TemporaryFilesClearResponse(cleared.deletedFiles(), cleared.deletedBytes(), cleared.skippedFiles(), minAge));
	}
}
