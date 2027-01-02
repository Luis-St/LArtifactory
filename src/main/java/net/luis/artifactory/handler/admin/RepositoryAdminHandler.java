package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.dto.request.CreateRepositoryRequest;
import net.luis.artifactory.dto.request.UpdateRepositoryRequest;
import net.luis.artifactory.dto.response.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingChange;
import net.luis.artifactory.signing.SignatureService;
import net.luis.artifactory.vulnerability.VulnerabilityService;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.net.URI;
import java.util.*;

public class RepositoryAdminHandler {
	
	private static final int DEFAULT_PACKAGE_LIMIT = 100;
	private static final int MAX_PACKAGE_LIMIT = 500;
	private static final int DEFAULT_FILE_LIMIT = 1000;
	private static final int MAX_FILE_LIMIT = 5000;
	public static final String TOTAL_COUNT_HEADER = "X-Total-Count";
	private final Services services;
	
	public RepositoryAdminHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}
	
	private static long queryLong(@NonNull Context ctx, @NonNull String name, long defaultValue, long max) {
		String value = ctx.queryParam(name);
		if (value == null || value.isBlank()) {
			return defaultValue;
		}
		try {
			return Math.clamp(Long.parseLong(value.strip()), 0, max);
		} catch (NumberFormatException e) {
			throw HttpError.badRequest("Query parameter " + name + " must be a number");
		}
	}
	
	/**
	 * Validates the upstream url of a remote repository, the {@code sparse+} prefix of a Cargo index url is dropped, it only tells Cargo the protocol.<br>
	 */
	@NonNull
	private static String validateRemoteUrl(CreateRepositoryRequest.@NonNull Remote remote, @NonNull RepositoryType type) {
		String url = remote.url();
		if (url == null || url.isBlank()) {
			throw HttpError.badRequest("remote.url is required for a remote repository");
		}
		String trimmed = url.strip();
		if (type == RepositoryType.CARGO && trimmed.regionMatches(true, 0, "sparse+", 0, "sparse+".length())) {
			trimmed = trimmed.substring("sparse+".length());
		}
		String lower = trimmed.toLowerCase(Locale.ROOT);
		if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
			throw HttpError.badRequest("remote.url must be an http or https url");
		}
		if (trimmed.length() > 1024) {
			throw HttpError.badRequest("remote.url must have at most 1024 characters");
		}
		return trimmed;
	}
	
	/**
	 * Validates the upstream key of a remote repository, only a Debian upstream signs its indexes with OpenPGP.<br>
	 *
	 * @return The key, empty if it is removed, null if the request does not change it
	 */
	@Nullable
	private static String validateUpstreamKey(CreateRepositoryRequest.@NonNull Remote remote, @NonNull RepositoryType type) {
		String key = remote.upstreamKey();
		if (key == null) {
			return null;
		}
		if (key.isBlank()) {
			return "";
		}
		if (type != RepositoryType.DEBIAN) {
			throw HttpError.badRequest("remote.upstreamKey is only supported by debian repositories");
		}
		if (key.length() > 1024 * 1024) {
			throw HttpError.badRequest("remote.upstreamKey must have at most 1 MiB");
		}
		try {
			OpenPgpVerifier.publicKeys(key);
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest("remote.upstreamKey is not an armored OpenPGP public key: " + e.getMessage());
		}
		return key.strip();
	}
	
	@NonNull
	private static List<String> normalizeMembers(@NonNull List<String> members) {
		List<String> result = new ArrayList<>();
		for (String member : members) {
			if (member == null || member.isBlank()) {
				continue;
			}
			String trimmed = member.strip();
			if (!result.contains(trimmed)) {
				result.add(trimmed);
			}
		}
		return result;
	}
	
	@org.jspecify.annotations.Nullable
	private static String blankToNull(@org.jspecify.annotations.Nullable String value) {
		return value == null || value.isBlank() ? null : value.strip();
	}
	
	/**
	 * npm, Cargo and Go forbid overwriting a published version, their clients and caches assume a version never changes,
	 * so the handlers of these types never redeploy and the flag is rejected instead of silently ignored.<br>
	 * A changed Go module would additionally fail the checksum of every {@code go.sum} that already lists the version.<br>
	 */
	private static void requireRedeploySupported(@NonNull RepositoryType type, @Nullable Boolean allowRedeploy) {
		if (Boolean.TRUE.equals(allowRedeploy) && (type == RepositoryType.NPM || type == RepositoryType.CARGO || type == RepositoryType.GO)) {
			throw HttpError.badRequest(type.id() + " repositories do not support redeploys, published versions are immutable");
		}
	}
	
	/**
	 * Validates the mutable tag patterns of a request, only OCI repositories have tags that are protected like releases.<br>
	 * The tags of npm are moved freely and the other types have no tags, so patterns for them are rejected instead of silently ignored.<br>
	 *
	 * @return The validated patterns, null if the request does not change them
	 */
	@Nullable
	private static List<String> validateMutableTags(@NonNull RepositoryType type, @Nullable List<String> mutableTags) {
		if (mutableTags == null) {
			return null;
		}
		List<String> patterns;
		try {
			patterns = MutableTags.validate(mutableTags);
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest(e.getMessage());
		}
		if (!patterns.isEmpty() && type != RepositoryType.OCI) {
			throw HttpError.badRequest("Only oci repositories support mutable tags");
		}
		return patterns;
	}
	
	@OpenApi(
		summary = "List repositories readable by the caller",
		operationId = "listRepositories",
		path = "/api/repositories",
		methods = HttpMethod.GET,
		tags = "Repositories",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = RepositoryResponse[].class))
	)
	public void list(@NonNull Context ctx) throws Exception {
		AccessResolver resolver = this.services.auth().resolver(this.services.auth().authenticate(ctx));
		List<RepositoryResponse> result = new ArrayList<>();
		for (RepositoryEntity repository : this.services.repositories().list()) {
			RepositoryAccess access = resolver.access(repository);
			if (access.allowsAny(AccessLevel.READ)) {
				result.add(this.response(ctx, access));
			}
		}
		ctx.json(result);
	}
	
	/**
	 * Builds a repository response enriched with its class (local/remote/virtual), the remote/virtual settings and the access level of the caller.<br>
	 */
	@NonNull
	RepositoryResponse response(@NonNull Context ctx, @Nullable Principal principal, @NonNull RepositoryEntity repository) throws Exception {
		return this.response(ctx, this.services.auth().access(principal, repository));
	}
	
	@NonNull
	private RepositoryResponse response(@NonNull Context ctx, @NonNull RepositoryAccess access) throws Exception {
		RepositoryEntity repository = access.repository();
		RepositoryClass kind = this.services.repositories().classOf(repository.id());
		RepositoryResponse.RemoteInfo remote = null;
		List<String> members = List.of();
		if (kind == RepositoryClass.REMOTE) {
			var config = this.services.repositories().remoteConfig(repository.id());
			remote = config == null ? null : RepositoryResponse.RemoteInfo.of(config);
		} else if (kind == RepositoryClass.VIRTUAL) {
			members = this.services.repositories().virtualMembers(repository.id()).stream().map(member -> this.memberName(member.member())).toList();
		}
		AccessLevel level = access.principal() == null ? null : access.maxLevel();
		boolean restricted = level != null && !access.allows(level);
		Long maxSize = this.services.repositorySettings().get(repository.id(), ArtifactService.MAX_SIZE);
		return RepositoryResponse.of(repository, this.repositoryUrl(ctx, repository), kind.name(), remote, members, level == null ? null : level.name(), restricted, maxSize);
	}
	
	/**
	 * The url clients use for the repository, the root of a host mapped to it with {@code ARTIFACTORY_HOST_REPOSITORIES} if there is one.<br>
	 */
	@NonNull
	private String repositoryUrl(@NonNull Context ctx, @NonNull RepositoryEntity repository) throws Exception {
		String baseUrl = Requests.baseUrl(ctx, this.services.config());
		for (Map.Entry<String, String> mapping : this.services.config().hostRepositories().entrySet()) {
			RepositoryEntity mapped = this.services.repositories().mapped(mapping.getValue());
			if (mapped != null && mapped.id().equals(repository.id())) {
				return baseUrl.substring(0, baseUrl.indexOf("://") + 3) + mapping.getKey();
			}
		}
		return baseUrl + "/" + repository.type() + "/" + repository.name();
	}
	
	@OpenApi(
		summary = "Get a repository",
		operationId = "getRepository",
		path = "/api/repositories/{type}/{name}",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = RepositoryResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void get(@NonNull Context ctx) throws Exception {
		ctx.json(this.response(ctx, this.readable(ctx)));
	}
	
	@OpenApi(
		summary = "Create a repository",
		description = "Types: maven, generic, pypi, npm, nuget, cargo, oci, debian, go. Every type can be a remote (remote) or a virtual (members) repository",
		operationId = "createRepository",
		path = "/api/repositories",
		methods = HttpMethod.POST,
		tags = "Repositories",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = CreateRepositoryRequest.class)),
		responses = {
			@OpenApiResponse(status = "201", content = @OpenApiContent(from = RepositoryResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void create(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		CreateRepositoryRequest request = ctx.bodyAsClass(CreateRepositoryRequest.class);
		if (request.name() == null || !RepositoryService.NAME_PATTERN.matcher(request.name()).matches()) {
			throw HttpError.badRequest("Invalid repository name, allowed: " + RepositoryService.NAME_PATTERN.pattern());
		}
		RepositoryType type = RepositoryType.byId(request.type());
		if (type == null) {
			throw HttpError.badRequest("Invalid repository type, allowed: " + Arrays.stream(RepositoryType.values()).map(RepositoryType::id).toList());
		}
		if (this.services.repositories().find(type, request.name()) != null) {
			throw HttpError.conflict("A " + type.id() + " repository named " + request.name() + " already exists");
		}
		
		requireRedeploySupported(type, request.allowRedeploy());
		List<String> mutableTags = validateMutableTags(type, request.mutableTags());
		boolean remote = request.remote() != null;
		boolean virtual = request.members() != null;
		if (remote && virtual) {
			throw HttpError.badRequest("A repository can not be both remote and virtual");
		}
		String remoteUrl = null;
		String upstreamKey = null;
		if (remote) {
			remoteUrl = validateRemoteUrl(request.remote(), type);
			upstreamKey = blankToNull(validateUpstreamKey(request.remote(), type));
		}
		List<String> members = virtual ? this.validateMembers(Objects.requireNonNull(request.members()), type) : List.of();
		String id = UUID.randomUUID().toString();
		
		RepositoryClass kind = remote ? RepositoryClass.REMOTE : virtual ? RepositoryClass.VIRTUAL : RepositoryClass.LOCAL;
		RemoteConfigEntity remoteConfig = null;
		if (remote) {
			CreateRepositoryRequest.Remote config = Objects.requireNonNull(request.remote());
			remoteConfig = new RemoteConfigEntity(id, Objects.requireNonNull(remoteUrl), Boolean.TRUE.equals(config.cacheEnabled()), blankToNull(config.username()), blankToNull(config.password()), upstreamKey);
		}
		RepositoryEntity repository = this.services.repositories().create(id, request.name(), type, kind, request.description(), Boolean.TRUE.equals(request.publicRead()), Boolean.TRUE.equals(request.allowRedeploy()),
			mutableTags == null ? List.of() : mutableTags, remoteConfig, members);
		String kindName = kind.name().toLowerCase(Locale.ROOT);
		this.services.audit().record(principal.username(), AuditService.REPOSITORY_CREATE, repository.reference(), type.id(), Requests.clientIp(ctx, this.services.config()), kindName + (repository.publicRead() ? ", publicRead" : ""));
		this.services.webhooks().dispatch(WebhookEvent.of(WebhookService.REPOSITORY_CREATED, repository, type.id()).with("type", type.id()).with("actor", principal.username()));
		ctx.status(201).json(this.response(ctx, principal, repository));
	}
	
	@OpenApi(
		summary = "Update a repository",
		operationId = "updateRepository",
		path = "/api/repositories/{type}/{name}",
		methods = HttpMethod.PATCH,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = UpdateRepositoryRequest.class)),
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = RepositoryResponse.class))
	)
	public void update(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		RepositoryEntity repository = this.require(ctx);
		UpdateRepositoryRequest request = ctx.bodyAsClass(UpdateRepositoryRequest.class);
		RepositoryType type = Objects.requireNonNull(RepositoryType.byId(repository.type()));
		requireRedeploySupported(type, request.allowRedeploy());
		List<String> mutableTags = validateMutableTags(type, request.mutableTags());
		
		// Everything is validated before anything is written, a rejected request leaves the repository unchanged
		RepositoryClass kind = this.services.repositories().classOf(repository.id());
		RemoteConfigEntity remote = null;
		if (request.remote() != null) {
			if (kind != RepositoryClass.REMOTE) {
				throw HttpError.badRequest("Repository " + repository.name() + " is not a remote repository");
			}
			String url = validateRemoteUrl(request.remote(), type);
			// Omitted fields keep their stored value, an empty username removes the upstream credentials
			RemoteConfigEntity stored = this.services.repositories().remoteConfig(repository.id());
			CreateRepositoryRequest.Remote changes = request.remote();
			boolean cacheEnabled = changes.cacheEnabled() != null ? changes.cacheEnabled() : stored != null && stored.cacheEnabled();
			// Stored credentials only follow a url of the same origin, they would otherwise be sent to another host, e.g. a public mirror
			RemoteConfigEntity kept = stored != null && UpstreamPolicy.sameOrigin(URI.create(stored.url()), URI.create(url)) ? stored : null;
			String username = changes.username() != null ? blankToNull(changes.username()) : kept == null ? null : kept.username();
			String password = username == null ? null : changes.password() != null ? blankToNull(changes.password()) : kept == null ? null : kept.password();
			String key = validateUpstreamKey(changes, type);
			String upstreamKey = key != null ? blankToNull(key) : stored == null ? null : stored.upstreamKey();
			remote = new RemoteConfigEntity(repository.id(), url, cacheEnabled, username, password, upstreamKey);
		}
		List<String> members = null;
		if (request.members() != null) {
			if (kind != RepositoryClass.VIRTUAL) {
				throw HttpError.badRequest("Repository " + repository.name() + " is not a virtual repository");
			}
			members = this.validateMembers(request.members(), type);
			if (members.contains(repository.id())) {
				throw HttpError.badRequest("A virtual repository can not be its own member");
			}
		}
		this.services.repositories().update(repository.id(), request.description(), request.publicRead(), request.allowRedeploy(), mutableTags, remote, members);
		this.services.audit().record(principal.username(), AuditService.REPOSITORY_UPDATE, repository.reference(), null, Requests.clientIp(ctx, this.services.config()), null);
		ctx.json(this.response(ctx, principal, Objects.requireNonNull(this.services.repositories().byId(repository.id()))));
	}
	
	@OpenApi(
		summary = "Delete a repository with all its content",
		operationId = "deleteRepository",
		path = "/api/repositories/{type}/{name}",
		methods = HttpMethod.DELETE,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		responses = @OpenApiResponse(status = "204")
	)
	public void delete(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		RepositoryEntity repository = this.require(ctx);
		this.services.repositories().delete(repository.id());
		this.services.audit().record(principal.username(), AuditService.REPOSITORY_DELETE, repository.reference(), repository.type(), Requests.clientIp(ctx, this.services.config()), null);
		this.services.webhooks().dispatch(WebhookEvent.of(WebhookService.REPOSITORY_DELETED, repository, repository.type()).with("type", repository.type()).with("actor", principal.username()));
		ctx.status(204);
	}
	
	@OpenApi(
		summary = "List the packages and versions of a repository",
		operationId = "listPackages",
		path = "/api/repositories/{type}/{name}/packages",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		queryParams = {
			@OpenApiParam(name = "q", description = "Filter packages by name"),
			@OpenApiParam(name = "offset", type = Integer.class, description = "Number of packages to skip"),
			@OpenApiParam(name = "limit", type = Integer.class, description = "Maximum number of packages (default " + DEFAULT_PACKAGE_LIMIT + ", at most " + MAX_PACKAGE_LIMIT + ")")
		},
		responses = @OpenApiResponse(
			status = "200",
			content = @OpenApiContent(from = PackageResponse[].class),
			headers = @OpenApiParam(name = TOTAL_COUNT_HEADER, type = Long.class, description = "Total number of matching packages")
		)
	)
	public void packages(@NonNull Context ctx) throws Exception {
		RepositoryAccess access = this.readable(ctx);
		RepositoryEntity repository = access.repository();
		String query = Objects.requireNonNullElse(ctx.queryParam("q"), "").strip();
		long offset = queryLong(ctx, "offset", 0, Long.MAX_VALUE);
		long limit = queryLong(ctx, "limit", DEFAULT_PACKAGE_LIMIT, MAX_PACKAGE_LIMIT);
		List<String> names;
		long total;
		if (access.allows(AccessLevel.READ)) {
			names = this.services.packages().packageNames(repository.id(), query, offset, limit);
			total = this.services.packages().countPackages(repository.id(), query);
		} else {
			// A restricted caller only sees the packages it may read, so they are filtered before paging and counting
			List<String> visible = this.services.packages().packageNames(repository.id(), query, 0, Long.MAX_VALUE).stream().filter(name -> access.allowsPackage(AccessLevel.READ, name)).toList();
			names = visible.subList((int) Math.min(offset, visible.size()), (int) Math.min(visible.size(), offset + limit));
			total = visible.size();
		}
		// Versions and tags of the whole page are loaded with one query each
		Map<String, List<PackageVersionEntity>> versionsByName = this.services.packages().versions(repository.id(), names);
		Map<String, Map<String, String>> tagsByName = this.services.packages().tags(repository.id(), names);
		Map<String, Map<String, DownloadStats>> downloadsByName = this.services.downloads().versions(repository.id(), names);
		VulnerabilityService.Overview vulnerabilities = this.services.vulnerabilities().overview(repository.id(), names);
		List<PackageResponse> result = new ArrayList<>();
		for (String packageName : names) {
			List<PackageVersionEntity> visibleVersions = versionsByName.getOrDefault(packageName, List.of()).stream().filter(version -> access.allowsVersion(AccessLevel.READ, packageName, version.version())).toList();
			Set<String> visibleIds = visibleVersions.stream().map(PackageVersionEntity::version).collect(java.util.stream.Collectors.toSet());
			Map<String, DownloadStats> downloads = new HashMap<>(downloadsByName.getOrDefault(packageName, Map.of()));
			downloads.keySet().retainAll(visibleIds);
			List<PackageResponse.VersionResponse> versions = visibleVersions.stream()
				.map(version -> PackageResponse.VersionResponse.of(version, downloads.getOrDefault(version.version(), DownloadStats.NONE), vulnerabilities.version(packageName, version.version())))
				.toList();
			Map<String, String> tags = new LinkedHashMap<>(tagsByName.getOrDefault(packageName, Map.of()));
			tags.values().retainAll(visibleIds);
			DownloadStats visibleTotal = DownloadStatisticsService.total(downloads);
			result.add(new PackageResponse(packageName, versions, tags, visibleTotal.count(), visibleTotal.lastDownloadedAt(), vulnerabilities.pkg(packageName, visibleIds)));
		}
		ctx.header(TOTAL_COUNT_HEADER, String.valueOf(total));
		ctx.json(result);
	}
	
	@OpenApi(
		summary = "Delete a package version (or the whole package if no version is given) including its files",
		operationId = "deletePackage",
		path = "/api/repositories/{type}/{name}/packages",
		methods = HttpMethod.DELETE,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		queryParams = {
			@OpenApiParam(name = "package", required = true),
			@OpenApiParam(name = "version")
		},
		responses = @OpenApiResponse(status = "204")
	)
	public void deletePackage(@NonNull Context ctx) throws Exception {
		RepositoryEntity repository = this.require(ctx);
		RepositoryAccess access = this.services.auth().authorizeAny(ctx, repository, AccessLevel.DELETE, "Basic realm=\"" + repository.name() + "\"");
		Principal principal = access.principal();
		String packageName = ctx.queryParam("package");
		String version = ctx.queryParam("version");
		if (packageName == null || packageName.isBlank()) {
			throw HttpError.badRequest("Missing query parameter: package");
		}
		
		this.services.artifacts().transaction(work -> {
			List<String> versions = version != null ? List.of(version) : this.services.packages().versions(work, repository.id(), packageName).stream().map(PackageVersionEntity::version).toList();
			if (!access.allows(AccessLevel.DELETE)) {
				// Every file that goes with the package or version has to be deletable, otherwise nothing is deleted
				boolean readable = access.allowsPackage(AccessLevel.READ, packageName);
				if (!access.allowsPackage(AccessLevel.DELETE, packageName)) {
					throw readable ? access.forbidden(AccessLevel.DELETE, packageName) : HttpError.notFound();
				}
				for (String current : versions) {
					for (FileEntity file : this.services.artifacts().listByVersion(work, repository.id(), packageName, current)) {
						if (!access.allowsFile(AccessLevel.DELETE, file)) {
							throw access.allowsFile(AccessLevel.READ, file) ? access.forbidden(AccessLevel.DELETE, file.path()) : access.forbidden(AccessLevel.DELETE, packageName);
						}
					}
				}
			}
			boolean deleted = false;
			for (String current : versions) {
				deleted |= this.services.packages().delete(work, repository.id(), packageName, current);
				deleted |= this.services.artifacts().deleteVersion(work, repository.id(), packageName, current) > 0;
			}
			if (!deleted) {
				throw HttpError.notFound();
			}
			if (version == null) {
				this.services.packages().deleteTags(work, repository.id(), packageName);
			} else {
				for (Map.Entry<String, String> tag : this.services.packages().tags(work, repository.id(), packageName).entrySet()) {
					if (tag.getValue().equals(version)) {
						this.services.packages().deleteTag(work, repository.id(), packageName, tag.getKey());
					}
				}
			}
			return null;
		});
		String target = version == null ? packageName : packageName + "@" + version;
		this.services.audit().record(principal == null ? null : principal.username(), AuditService.PACKAGE_DELETE, repository.reference(), target, Requests.clientIp(ctx, this.services.config()), null);
		this.services.webhooks().dispatch(WebhookEvent.of(WebhookService.PACKAGE_DELETED, repository, target)
			.with("package", packageName).with("version", version).with("actor", principal == null ? null : principal.username()));
		ctx.status(204);
	}
	
	@OpenApi(
		summary = "List the files of a repository",
		operationId = "listFiles",
		path = "/api/repositories/{type}/{name}/files",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		queryParams = {
			@OpenApiParam(name = "prefix", description = "Only list files below this path"),
			@OpenApiParam(name = "offset", type = Integer.class, description = "Number of files to skip"),
			@OpenApiParam(name = "limit", type = Integer.class, description = "Maximum number of files (default " + DEFAULT_FILE_LIMIT + ", at most " + MAX_FILE_LIMIT + ")")
		},
		responses = @OpenApiResponse(
			status = "200",
			content = @OpenApiContent(from = FileResponse[].class),
			headers = @OpenApiParam(name = TOTAL_COUNT_HEADER, type = Long.class, description = "Total number of matching files")
		)
	)
	public void files(@NonNull Context ctx) throws Exception {
		RepositoryAccess access = this.readable(ctx);
		RepositoryEntity repository = access.repository();
		String prefix = Objects.requireNonNullElse(ctx.queryParam("prefix"), "");
		long offset = queryLong(ctx, "offset", 0, Long.MAX_VALUE);
		long limit = queryLong(ctx, "limit", DEFAULT_FILE_LIMIT, MAX_FILE_LIMIT);
		if (!access.allows(AccessLevel.READ)) {
			List<FileEntity> visible = this.services.artifacts().list(repository.id(), prefix).stream().filter(file -> access.allowsFile(AccessLevel.READ, file)).toList();
			ctx.header(TOTAL_COUNT_HEADER, String.valueOf(visible.size()));
			ctx.json(BrowseHandler.fileResponses(this.services, visible.subList((int) Math.min(offset, visible.size()), (int) Math.min(visible.size(), offset + limit))));
			return;
		}
		ctx.header(TOTAL_COUNT_HEADER, String.valueOf(this.services.artifacts().count(repository.id(), prefix)));
		ctx.json(BrowseHandler.fileResponses(this.services, this.services.artifacts().list(repository.id(), prefix, offset, limit)));
	}
	
	@NonNull
	private List<SettingResponse> settingResponses(@NonNull RepositoryEntity repository) throws Exception {
		Map<String, RepositorySettingEntity> stored = this.services.repositorySettings().stored(repository.id());
		List<SettingResponse> result = new ArrayList<>();
		RepositoryClass kind = this.services.repositories().classOf(repository.id());
		for (Setting<?> setting : this.services.repositorySettings().available(RepositoryType.byId(repository.type()), kind)) {
			RepositorySettingEntity entity = stored.get(setting.key());
			result.add(entity == null ? SettingResponse.of(setting, null, null, null) : SettingResponse.of(setting, entity.value(), entity.updatedAt(), entity.updatedBy()));
		}
		return result;
	}
	
	@OpenApi(
		summary = "List the settings of a repository with their values (admin)",
		description = "Contains the storage quota and the settings of the jobs per repository that are enabled for the instance and apply to the class and type of the repository",
		operationId = "listRepositorySettings",
		path = "/api/repositories/{type}/{name}/settings",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = SettingResponse[].class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void settings(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		ctx.json(this.settingResponses(this.require(ctx)));
	}
	
	@OpenApi(
		summary = "Change settings of a repository (admin)",
		description = "The body is a json object of the new values by setting key, null resets a setting to its default value, e.g. {\"storage.max-size\": null} removes the storage quota",
		operationId = "updateRepositorySettings",
		path = "/api/repositories/{type}/{name}/settings",
		methods = HttpMethod.PATCH,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = Map.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = SettingResponse[].class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void updateSettings(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		RepositoryEntity repository = this.require(ctx);
		RepositoryClass kind = this.services.repositories().classOf(repository.id());
		List<SettingChange> changes = this.services.repositorySettings().update(repository.id(), RepositoryType.byId(repository.type()), kind, SettingsAdminHandler.changes(ctx), principal.username());
		if (!changes.isEmpty()) {
			this.services.audit().record(principal.username(), AuditService.REPOSITORY_SETTINGS_UPDATE, repository.reference(), SettingChange.keys(changes), Requests.clientIp(ctx, this.services.config()), SettingChange.describe(changes));
			// A repository that starts to verify signatures gets the status of its files in the background, instead of on the first view of each version
			if (changes.stream().anyMatch(change -> change.setting().key().equals(SignatureService.POLICY.key()))) {
				this.services.scheduler().runNow(SignatureHandler.SIGNATURE_JOB, principal.username());
			}
		}
		ctx.json(this.settingResponses(repository));
	}
	
	/**
	 * The name of a member, it has the same type as its virtual repository.<br>
	 */
	@NonNull
	private String memberName(@NonNull String id) {
		String reference = this.services.repositories().reference(id);
		return reference.substring(reference.indexOf('/') + 1);
	}
	
	/**
	 * Validates the members of a virtual repository, given by their name or as {@code type/name}.<br>
	 *
	 * @return The ids of the members in their order
	 */
	@NonNull
	private List<String> validateMembers(@NonNull List<String> members, @NonNull RepositoryType type) throws Exception {
		List<String> normalized = normalizeMembers(members);
		if (normalized.isEmpty()) {
			throw HttpError.badRequest("A virtual repository needs at least one member");
		}
		Set<String> ids = new LinkedHashSet<>();
		for (String member : normalized) {
			// A name without a type is a repository of the type of the virtual repository, nothing else can be a member
			RepositoryEntity memberRepository = member.indexOf('/') < 0 ? this.services.repositories().find(type, member) : this.services.repositories().resolve(member);
			if (memberRepository == null) {
				throw HttpError.notFound("No such member repository: " + member);
			}
			if (!memberRepository.type().equals(type.id())) {
				throw HttpError.badRequest("Member " + member + " must have the same type (" + type.id() + ")");
			}
			if (this.services.repositories().classOf(memberRepository.id()) == RepositoryClass.VIRTUAL) {
				throw HttpError.badRequest("Member " + member + " is itself a virtual repository, which is not allowed");
			}
			ids.add(memberRepository.id());
		}
		return List.copyOf(ids);
	}
	
	@NonNull
	private RepositoryEntity require(@NonNull Context ctx) throws Exception {
		return this.services.repositories().require(ctx.pathParam("type"), ctx.pathParam("name"));
	}
	
	/**
	 * Requires read access to at least a part of the repository, the content is filtered by the returned access.<br>
	 */
	@NonNull
	private RepositoryAccess readable(@NonNull Context ctx) throws Exception {
		RepositoryEntity repository = this.require(ctx);
		return this.services.auth().authorizeAny(ctx, repository, AccessLevel.READ, "Basic realm=\"" + repository.name() + "\"");
	}
}
