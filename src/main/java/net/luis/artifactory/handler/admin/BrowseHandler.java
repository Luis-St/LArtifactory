package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.Conditions;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.PackageVersionEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.dto.response.*;
import net.luis.artifactory.handler.format.PackageDocuments;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.vulnerability.VulnerabilityService;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import net.luis.utils.io.database.expression.SqlExpression;
import net.luis.utils.io.database.type.SqlTypes;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static net.luis.artifactory.database.Tables.*;

/**
 * Read endpoints of the web ui that aggregate on the server, so the ui never has to load every package and file of every repository.<br>
 * All of them only consider the repositories the caller can read and answer anonymous callers for public repositories.<br>
 */
public class BrowseHandler {
	
	private static final int RECENT_LIMIT = 10;
	private static final Duration ACTIVITY_WINDOW = Duration.ofDays(31);
	private static final int DEFAULT_LIMIT = 50;
	private static final int MAX_LIMIT = 500;
	private static final int MAX_SEARCH_LIMIT = 50;
	/**
	 * The only path of the management api a ticket is created for, the download of a backup archive by an administrator.<br>
	 */
	private static final Pattern BACKUP_DOWNLOAD = Pattern.compile("/api/backups/[0-9a-f-]+/download");
	private final Services services;
	
	public BrowseHandler(@NonNull Services services) {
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
	
	private static boolean descending(@NonNull Context ctx, boolean defaultValue) {
		String value = ctx.queryParam("dir");
		if (value == null || value.isBlank()) {
			return defaultValue;
		}
		return switch (value.strip().toLowerCase(Locale.ROOT)) {
			case "asc" -> false;
			case "desc" -> true;
			default -> throw HttpError.badRequest("Query parameter dir must be asc or desc");
		};
	}
	
	@NonNull
	private static String text(@NonNull Context ctx, @NonNull String name) {
		return Objects.requireNonNullElse(ctx.queryParam(name), "").strip();
	}
	
	private static long number(@Nullable Long value) {
		return value == null ? 0 : value;
	}
	
	@NonNull
	private static <T> List<T> page(@NonNull List<T> list, long offset, long limit) {
		if (offset >= list.size()) {
			return List.of();
		}
		return list.subList((int) offset, (int) Math.min(list.size(), offset + limit));
	}
	
	/**
	 * Builds the responses of files with their download statistics, loaded with one query per repository.<br>
	 */
	@NonNull
	static List<FileResponse> fileResponses(@NonNull Services services, @NonNull List<FileEntity> files) throws SqlException {
		Map<DownloadStatisticsService.Key, DownloadStats> downloads = services.downloads().files(files);
		return files.stream().map(file -> FileResponse.of(file, services.repositories().reference(file.repository()), downloads.getOrDefault(new DownloadStatisticsService.Key(file.repository(), file.path()), DownloadStats.NONE))).toList();
	}
	
	/**
	 * The repositories the caller can read at least a part of, with what it may read.<br>
	 */
	@NonNull
	private Map<String, RepositoryAccess> readable(@Nullable Principal principal, @Nullable String type, @Nullable String repository) throws SqlException {
		AccessResolver resolver = this.services.auth().resolver(principal);
		Map<String, RepositoryAccess> result = new LinkedHashMap<>();
		for (RepositoryEntity entity : this.services.repositories().list()) {
			if ((type == null || type.isEmpty() || entity.type().equals(type)) && (repository == null || repository.isEmpty() || entity.isReferredBy(repository))) {
				RepositoryAccess access = resolver.access(entity);
				if (access.allowsAny(AccessLevel.READ)) {
					result.put(entity.id(), access);
				}
			}
		}
		return result;
	}
	
	/**
	 * The readable local and remote repositories, virtual repositories store nothing themselves and are left out of the content queries.<br>
	 */
	@NonNull
	private Map<String, RepositoryAccess> stored(@NonNull Map<String, RepositoryAccess> repositories) throws SqlException {
		Map<String, RepositoryAccess> result = new LinkedHashMap<>();
		for (RepositoryAccess access : repositories.values()) {
			if (this.services.repositories().classOf(access.repository().id()) != RepositoryClass.VIRTUAL) {
				result.put(access.repository().id(), access);
			}
		}
		return result;
	}
	
	/**
	 * The ids of the repositories the caller can read completely, their content is queried and paged by the database.<br>
	 */
	private static String @NonNull [] complete(@NonNull Map<String, RepositoryAccess> repositories) {
		return repositories.values().stream().filter(access -> access.allows(AccessLevel.READ)).map(access -> access.repository().id()).toArray(String[]::new);
	}
	
	/**
	 * The repositories the caller can read only a part of, their content is loaded and filtered in memory, so nothing it may not read is listed or counted.<br>
	 */
	@NonNull
	private static List<RepositoryAccess> partial(@NonNull Map<String, RepositoryAccess> repositories) {
		return repositories.values().stream().filter(access -> !access.allows(AccessLevel.READ)).toList();
	}
	
	/**
	 * The files and versions of a repository the caller may read.<br>
	 */
	@NonNull
	private Content visible(@NonNull RepositoryAccess access) throws SqlException {
		String name = access.repository().id();
		List<FileEntity> files = this.services.artifacts().list(name, "").stream().filter(file -> access.allowsFile(AccessLevel.READ, file)).toList();
		List<PackageVersionEntity> versions = this.services.packages().allVersions(name).stream().filter(version -> access.allowsVersion(AccessLevel.READ, version.packageName(), version.version())).toList();
		return new Content(files, versions);
	}
	
	/**
	 * Merges rows that are sorted the same way and returns one page of them.<br>
	 */
	@NonNull
	private static <T> List<T> mergePage(@NonNull List<T> first, @NonNull List<T> second, @NonNull Comparator<T> comparator, long offset, long limit) {
		List<T> merged = new ArrayList<>(first.size() + second.size());
		merged.addAll(first);
		merged.addAll(second);
		merged.sort(comparator);
		return page(merged, offset, limit);
	}
	
	@OpenApi(
		summary = "Content counts of the readable repositories, the newest publications and the publications per hour of the last 31 days",
		operationId = "summary",
		path = "/api/summary",
		methods = HttpMethod.GET,
		tags = "Browse",
		queryParams = @OpenApiParam(name = "repository", description = "Only summarize this repository"),
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = SummaryResponse.class))
	)
	public void summary(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().authenticate(ctx);
		Map<String, RepositoryAccess> repositories = this.readable(principal, null, text(ctx, "repository"));
		Map<String, RepositoryAccess> stored = this.stored(repositories);
		String[] names = complete(stored);
		
		Map<String, long[]> files = new HashMap<>();
		Map<String, Instant> lastUploads = new HashMap<>();
		Map<String, long[]> versions = new HashMap<>();
		List<PackageVersionEntity> newest = new ArrayList<>();
		List<Map.Entry<String, Instant>> events = new ArrayList<>();
		Instant since = Instant.now().minus(ACTIVITY_WINDOW);
		if (names.length > 0) {
			for (var row : this.services.database().from(FILES).select(FILE_REPOSITORY, Sql.count(FILE_PATH, false), Sql.sum(FILE_SIZE), Sql.max(FILE_CREATED_AT))
				.where(Sql.in(FILE_REPOSITORY, names)).groupBy(FILE_REPOSITORY).fetch()) {
				files.put(row.first(), new long[] { number(row.second()), number(row.third()) });
				lastUploads.put(row.first(), row.fourth());
			}
			for (var row : this.services.database().from(PACKAGE_VERSIONS).select(VERSION_REPOSITORY, Sql.count(VERSION_PACKAGE, true), Sql.count(VERSION_VERSION, false))
				.where(Sql.in(VERSION_REPOSITORY, names)).groupBy(VERSION_REPOSITORY).fetch()) {
				versions.put(row.first(), new long[] { number(row.second()), number(row.third()) });
			}
			newest.addAll(this.services.database().from(PACKAGE_VERSIONS).select()
				.where(Sql.in(VERSION_REPOSITORY, names)).orderBy(VERSION_CREATED_AT.descending()).limit(RECENT_LIMIT).fetch());
			
			// Package versions are counted for package types and files for generic repositories, which have no packages
			String[] generic = Arrays.stream(names).filter(name -> RepositoryType.GENERIC == stored.get(name).type()).toArray(String[]::new);
			String[] packaged = Arrays.stream(names).filter(name -> RepositoryType.GENERIC != stored.get(name).type()).toArray(String[]::new);
			if (packaged.length > 0) {
				this.services.database().from(PACKAGE_VERSIONS).select(VERSION_REPOSITORY, VERSION_CREATED_AT)
					.where(SqlCondition.allOf(Sql.in(VERSION_REPOSITORY, packaged), Sql.before(VERSION_CREATED_AT, since).not())).fetch()
					.forEach(row -> events.add(Map.entry(row.first(), row.second())));
			}
			if (generic.length > 0) {
				this.services.database().from(FILES).select(FILE_REPOSITORY, FILE_CREATED_AT)
					.where(SqlCondition.allOf(Sql.in(FILE_REPOSITORY, generic), Sql.before(FILE_CREATED_AT, since).not())).fetch()
					.forEach(row -> events.add(Map.entry(row.first(), row.second())));
			}
		}
		for (RepositoryAccess access : partial(stored)) {
			String name = access.repository().id();
			Content content = this.visible(access);
			files.put(name, new long[] { content.files().size(), content.files().stream().mapToLong(FileEntity::size).sum() });
			content.files().stream().map(FileEntity::createdAt).max(Comparator.naturalOrder()).ifPresent(last -> lastUploads.put(name, last));
			versions.put(name, new long[] { content.versions().stream().map(PackageVersionEntity::packageName).distinct().count(), content.versions().size() });
			newest.addAll(content.versions());
			if (access.type() == RepositoryType.GENERIC) {
				content.files().stream().filter(file -> !file.createdAt().isBefore(since)).forEach(file -> events.add(Map.entry(name, file.createdAt())));
			} else {
				content.versions().stream().filter(version -> !version.createdAt().isBefore(since)).forEach(version -> events.add(Map.entry(name, version.createdAt())));
			}
		}
		
		newest.sort(Comparator.comparing(PackageVersionEntity::createdAt).reversed());
		List<SummaryResponse.RecentVersion> recent = new ArrayList<>();
		for (PackageVersionEntity entity : newest.subList(0, Math.min(RECENT_LIMIT, newest.size()))) {
			List<String> tags = this.services.packages().tags(entity.repository(), entity.packageName()).entrySet().stream()
				.filter(tag -> tag.getValue().equals(entity.version())).map(Map.Entry::getKey).toList();
			recent.add(new SummaryResponse.RecentVersion(stored.get(entity.repository()).repository().reference(), stored.get(entity.repository()).repository().type(), entity.packageName(), entity.version(), entity.createdAt(), entity.createdBy(), tags));
		}
		Map<Instant, Map<String, Long>> activity = new TreeMap<>();
		for (Map.Entry<String, Instant> event : events) {
			activity.computeIfAbsent(event.getValue().truncatedTo(ChronoUnit.HOURS), _ -> new TreeMap<>()).merge(stored.get(event.getKey()).repository().type(), 1L, Long::sum);
		}
		
		List<SummaryResponse.RepositorySummary> summaries = new ArrayList<>();
		for (RepositoryAccess access : repositories.values()) {
			RepositoryEntity entity = access.repository();
			long[] fileCounts = files.getOrDefault(entity.id(), new long[2]);
			long[] versionCounts = versions.getOrDefault(entity.id(), new long[2]);
			summaries.add(new SummaryResponse.RepositorySummary(
				entity.name(), entity.type(), this.services.repositories().classOf(entity.id()).name(), entity.description(), entity.publicRead(),
				versionCounts[0], versionCounts[1], fileCounts[0], fileCounts[1], lastUploads.get(entity.id())
			));
		}
		List<SummaryResponse.ActivityBucket> buckets = activity.entrySet().stream().map(entry -> new SummaryResponse.ActivityBucket(entry.getKey(), entry.getValue())).toList();
		ctx.json(new SummaryResponse(summaries, recent, buckets));
	}
	
	@OpenApi(
		summary = "List the packages of all readable repositories, sorted and paged on the server",
		operationId = "listAllPackages",
		path = "/api/packages",
		methods = HttpMethod.GET,
		tags = "Browse",
		queryParams = {
			@OpenApiParam(name = "type", description = "Only packages of repositories of this type"),
			@OpenApiParam(name = "repository", description = "Only packages of this repository"),
			@OpenApiParam(name = "q", description = "Filter packages by name"),
			@OpenApiParam(name = "sort", description = "name, repository, versions, size, downloads or updated (default)"),
			@OpenApiParam(name = "dir", description = "asc or desc, default desc for updated, versions, size and downloads"),
			@OpenApiParam(name = "offset", type = Integer.class),
			@OpenApiParam(name = "limit", type = Integer.class, description = "Default " + DEFAULT_LIMIT + ", at most " + MAX_LIMIT)
		},
		responses = @OpenApiResponse(
			status = "200",
			content = @OpenApiContent(from = PackageSummaryResponse[].class),
			headers = @OpenApiParam(name = RepositoryAdminHandler.TOTAL_COUNT_HEADER, type = Long.class)
		)
	)
	public void packages(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().authenticate(ctx);
		Map<String, RepositoryAccess> stored = this.stored(this.readable(principal, text(ctx, "type"), text(ctx, "repository")));
		String query = text(ctx, "q");
		String sort = text(ctx, "sort").isEmpty() ? "updated" : text(ctx, "sort");
		boolean descending = descending(ctx, Set.of("updated", "versions", "size", "downloads").contains(sort));
		long offset = queryLong(ctx, "offset", 0, Long.MAX_VALUE);
		long limit = queryLong(ctx, "limit", DEFAULT_LIMIT, MAX_LIMIT);
		if (stored.isEmpty()) {
			ctx.header(RepositoryAdminHandler.TOTAL_COUNT_HEADER, "0");
			ctx.json(List.of());
			return;
		}
		String[] names = complete(stored);
		
		// One row per package with its version count and last publication, and the size of its files, the versions are only loaded for the page
		List<PackageRow> rows = new ArrayList<>();
		Map<DownloadStatisticsService.Key, long[]> sizes = new HashMap<>();
		Map<DownloadStatisticsService.Key, DownloadStats> downloads = new HashMap<>();
		// The versions and their downloads of the packages of a partially readable repository, only what the caller may read
		Map<DownloadStatisticsService.Key, List<PackageVersionEntity>> partialVersions = new HashMap<>();
		Map<DownloadStatisticsService.Key, Map<String, DownloadStats>> partialDownloads = new HashMap<>();
		if (names.length > 0) {
			SqlCondition condition = Sql.in(VERSION_REPOSITORY, names);
			if (!query.isEmpty()) {
				condition = SqlCondition.allOf(condition, Conditions.containsIgnoreCase(VERSION_PACKAGE, query));
			}
			for (var row : this.services.database().from(PACKAGE_VERSIONS).select(VERSION_REPOSITORY, VERSION_PACKAGE, Sql.count(VERSION_VERSION, false), Sql.max(VERSION_CREATED_AT))
				.where(condition).groupBy(VERSION_REPOSITORY, VERSION_PACKAGE).fetch()) {
				rows.add(new PackageRow(row.first(), row.second(), number(row.third()), row.fourth()));
			}
			for (var row : this.services.database().from(FILES).select(FILE_REPOSITORY, FILE_PACKAGE, Sql.count(FILE_PATH, false), Sql.sum(FILE_SIZE))
				.where(SqlCondition.allOf(Sql.in(FILE_REPOSITORY, names), Sql.isNull(FILE_PACKAGE).not())).groupBy(FILE_REPOSITORY, FILE_PACKAGE).fetch()) {
				sizes.put(new DownloadStatisticsService.Key(row.first(), row.second()), new long[] { number(row.third()), number(row.fourth()) });
			}
			downloads.putAll(this.services.downloads().packages(names));
		}
		String lowerQuery = query.toLowerCase(Locale.ROOT);
		for (RepositoryAccess access : partial(stored)) {
			Content content = this.visible(access);
			String name = access.repository().id();
			Map<DownloadStatisticsService.Key, DownloadStats> fileDownloads = this.services.downloads().files(content.files());
			for (FileEntity file : content.files()) {
				if (file.packageName() == null) {
					continue;
				}
				DownloadStatisticsService.Key key = new DownloadStatisticsService.Key(name, file.packageName());
				long[] size = sizes.computeIfAbsent(key, _ -> new long[2]);
				size[0]++;
				size[1] += file.size();
				DownloadStats stats = fileDownloads.getOrDefault(new DownloadStatisticsService.Key(name, file.path()), DownloadStats.NONE);
				downloads.merge(key, stats, DownloadStats::plus);
				if (file.version() != null) {
					partialDownloads.computeIfAbsent(key, _ -> new HashMap<>()).merge(file.version(), stats, DownloadStats::plus);
				}
			}
			for (PackageVersionEntity version : content.versions()) {
				if (lowerQuery.isEmpty() || version.packageName().toLowerCase(Locale.ROOT).contains(lowerQuery)) {
					partialVersions.computeIfAbsent(new DownloadStatisticsService.Key(name, version.packageName()), _ -> new ArrayList<>()).add(version);
				}
			}
		}
		partialVersions.forEach((key, versions) -> rows.add(new PackageRow(key.repository(), key.name(), versions.size(), versions.stream().map(PackageVersionEntity::createdAt).max(Comparator.naturalOrder()).orElse(null))));
		Function<PackageRow, long[]> sizeOf = row -> sizes.getOrDefault(new DownloadStatisticsService.Key(row.repository(), row.name()), new long[2]);
		Function<PackageRow, DownloadStats> downloadsOf = row -> downloads.getOrDefault(new DownloadStatisticsService.Key(row.repository(), row.name()), DownloadStats.NONE);
		Function<String, String> nameOf = id -> stored.get(id).repository().name();
		Comparator<PackageRow> comparator = switch (sort) {
			case "name" -> Comparator.comparing(row -> row.name().toLowerCase(Locale.ROOT));
			case "repository" -> Comparator.comparing(row -> nameOf.apply(row.repository()));
			case "versions" -> Comparator.comparingLong(PackageRow::versions);
			case "size" -> Comparator.comparingLong(row -> sizeOf.apply(row)[1]);
			case "downloads" -> Comparator.comparingLong(row -> downloadsOf.apply(row).count());
			case "updated" -> Comparator.comparing(PackageRow::updated, Comparator.nullsFirst(Comparator.naturalOrder()));
			default -> throw HttpError.badRequest("Query parameter sort must be name, repository, versions, size, downloads or updated");
		};
		comparator = comparator.thenComparing(PackageRow::name).thenComparing(row -> nameOf.apply(row.repository())).thenComparing(PackageRow::repository);
		rows.sort(descending ? comparator.reversed() : comparator);
		List<PackageRow> page = page(rows, offset, limit);
		
		Map<String, List<String>> byRepository = new LinkedHashMap<>();
		page.forEach(row -> byRepository.computeIfAbsent(row.repository(), _ -> new ArrayList<>()).add(row.name()));
		Map<String, Map<String, List<PackageVersionEntity>>> versions = new HashMap<>();
		Map<String, Map<String, Map<String, String>>> tags = new HashMap<>();
		Map<String, Map<String, Map<String, DownloadStats>>> versionDownloads = new HashMap<>();
		Map<String, VulnerabilityService.Overview> vulnerabilities = new HashMap<>();
		for (Map.Entry<String, List<String>> entry : byRepository.entrySet()) {
			versions.put(entry.getKey(), this.services.packages().versions(entry.getKey(), entry.getValue()));
			tags.put(entry.getKey(), this.services.packages().tags(entry.getKey(), entry.getValue()));
			versionDownloads.put(entry.getKey(), this.services.downloads().versions(entry.getKey(), entry.getValue()));
			vulnerabilities.put(entry.getKey(), this.services.vulnerabilities().overview(entry.getKey(), entry.getValue()));
		}
		List<PackageSummaryResponse> result = new ArrayList<>();
		for (PackageRow row : page) {
			long[] size = sizeOf.apply(row);
			DownloadStats total = downloadsOf.apply(row);
			DownloadStatisticsService.Key key = new DownloadStatisticsService.Key(row.repository(), row.name());
			List<PackageVersionEntity> rowVersions = partialVersions.containsKey(key) ? partialVersions.get(key) : versions.get(row.repository()).getOrDefault(row.name(), List.of());
			Map<String, DownloadStats> byVersion = partialVersions.containsKey(key) ? partialDownloads.getOrDefault(key, Map.of()) : versionDownloads.get(row.repository()).getOrDefault(row.name(), Map.of());
			Set<String> visible = rowVersions.stream().map(PackageVersionEntity::version).collect(Collectors.toSet());
			Map<String, String> rowTags = new LinkedHashMap<>(tags.get(row.repository()).getOrDefault(row.name(), Map.of()));
			rowTags.values().retainAll(visible);
			VulnerabilityService.Overview overview = vulnerabilities.get(row.repository());
			result.add(new PackageSummaryResponse(stored.get(row.repository()).repository().reference(), stored.get(row.repository()).repository().type(), row.name(),
				rowVersions.stream().map(version -> PackageResponse.VersionResponse.of(version, byVersion.getOrDefault(version.version(), DownloadStats.NONE), overview.version(row.name(), version.version()))).toList(),
				rowTags, size[0], size[1], row.updated(), total.count(), total.lastDownloadedAt(), overview.pkg(row.name(), visible)));
		}
		ctx.header(RepositoryAdminHandler.TOTAL_COUNT_HEADER, String.valueOf(rows.size()));
		ctx.json(result);
	}
	
	@OpenApi(
		summary = "List the files of all readable repositories, newest first by default",
		operationId = "listAllFiles",
		path = "/api/files",
		methods = HttpMethod.GET,
		tags = "Browse",
		queryParams = {
			@OpenApiParam(name = "type", description = "Only files of repositories of this type"),
			@OpenApiParam(name = "repository", description = "Only files of this repository"),
			@OpenApiParam(name = "q", description = "Filter files by path"),
			@OpenApiParam(name = "sort", description = "path, repository, size, downloads or uploaded (default)"),
			@OpenApiParam(name = "dir", description = "asc or desc, default desc for uploaded, size and downloads"),
			@OpenApiParam(name = "offset", type = Integer.class),
			@OpenApiParam(name = "limit", type = Integer.class, description = "Default " + DEFAULT_LIMIT + ", at most " + MAX_LIMIT)
		},
		responses = @OpenApiResponse(
			status = "200",
			content = @OpenApiContent(from = FileResponse[].class),
			headers = @OpenApiParam(name = RepositoryAdminHandler.TOTAL_COUNT_HEADER, type = Long.class)
		)
	)
	public void files(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().authenticate(ctx);
		Map<String, RepositoryAccess> stored = this.stored(this.readable(principal, text(ctx, "type"), text(ctx, "repository")));
		String query = text(ctx, "q");
		String sort = text(ctx, "sort").isEmpty() ? "uploaded" : text(ctx, "sort");
		boolean descending = descending(ctx, Set.of("uploaded", "size", "downloads").contains(sort));
		long offset = queryLong(ctx, "offset", 0, Long.MAX_VALUE);
		long limit = queryLong(ctx, "limit", DEFAULT_LIMIT, MAX_LIMIT);
		if (stored.isEmpty()) {
			ctx.header(RepositoryAdminHandler.TOTAL_COUNT_HEADER, "0");
			ctx.json(List.of());
			return;
		}
		SqlExpression<?> column = switch (sort) {
			case "path" -> FILE_PATH;
			case "repository" -> REPOSITORY_NAME;
			case "size" -> FILE_SIZE;
			// Files that were never downloaded have no statistics row and count as 0
			case "downloads" -> Sql.coalesce(DOWNLOAD_COUNT, Sql.of(0L, SqlTypes.LONG));
			case "uploaded" -> FILE_CREATED_AT;
			default -> throw HttpError.badRequest("Query parameter sort must be path, repository, size, downloads or uploaded");
		};
		String[] names = complete(stored);
		List<RepositoryAccess> partial = partial(stored);
		List<FileEntity> complete = List.of();
		long total = 0;
		if (names.length > 0) {
			SqlCondition condition = Sql.in(FILE_REPOSITORY, names);
			if (!query.isEmpty()) {
				condition = SqlCondition.allOf(condition, Conditions.containsIgnoreCase(FILE_PATH, query));
			}
			var select = this.services.database().from(FILES).select();
			if ("downloads".equals(sort)) {
				select = select.leftJoin(DOWNLOAD_STATS, SqlCondition.allOf(Sql.equalTo(DOWNLOAD_REPOSITORY, FILE_REPOSITORY), Sql.equalTo(DOWNLOAD_PATH, FILE_PATH)));
			}
			if ("repository".equals(sort)) {
				select = select.innerJoin(REPOSITORIES, Sql.equalTo(REPOSITORY_ID, FILE_REPOSITORY));
			}
			// With partially readable repositories the page is merged in memory, so the database returns every row up to the end of the page
			select = select.where(condition).orderBy(descending ? column.descending() : column.ascending(), FILE_REPOSITORY.ascending(), FILE_PATH.ascending()).limit(partial.isEmpty() ? limit : offset + limit);
			if (offset > 0 && partial.isEmpty()) {
				select = select.offset(offset);
			}
			complete = select.fetch();
			total = this.services.database().from(FILES).select().where(condition).count();
		}
		if (partial.isEmpty()) {
			ctx.header(RepositoryAdminHandler.TOTAL_COUNT_HEADER, String.valueOf(total));
			ctx.json(fileResponses(this.services, complete));
			return;
		}
		String lowerQuery = query.toLowerCase(Locale.ROOT);
		List<FileEntity> visible = new ArrayList<>();
		for (RepositoryAccess access : partial) {
			this.services.artifacts().list(access.repository().id(), "").stream()
				.filter(file -> access.allowsFile(AccessLevel.READ, file) && (lowerQuery.isEmpty() || file.path().toLowerCase(Locale.ROOT).contains(lowerQuery)))
				.forEach(visible::add);
		}
		List<FileEntity> candidates = new ArrayList<>(complete);
		candidates.addAll(visible);
		Map<DownloadStatisticsService.Key, DownloadStats> downloads = "downloads".equals(sort) ? this.services.downloads().files(candidates) : Map.of();
		Comparator<FileEntity> comparator = switch (sort) {
			case "path" -> Comparator.comparing(FileEntity::path);
			case "repository" -> Comparator.comparing(file -> stored.get(file.repository()).repository().name());
			case "size" -> Comparator.comparingLong(FileEntity::size);
			case "downloads" -> Comparator.comparingLong(file -> downloads.getOrDefault(new DownloadStatisticsService.Key(file.repository(), file.path()), DownloadStats.NONE).count());
			default -> Comparator.comparing(FileEntity::createdAt);
		};
		comparator = descending ? comparator.reversed() : comparator;
		comparator = comparator.thenComparing(FileEntity::repository).thenComparing(FileEntity::path);
		ctx.header(RepositoryAdminHandler.TOTAL_COUNT_HEADER, String.valueOf(total + visible.size()));
		ctx.json(fileResponses(this.services, mergePage(complete, visible, comparator, offset, limit)));
	}
	
	@OpenApi(
		summary = "Search the packages of all readable repositories by name",
		operationId = "search",
		path = "/api/search",
		methods = HttpMethod.GET,
		tags = "Browse",
		queryParams = {
			@OpenApiParam(name = "q", required = true),
			@OpenApiParam(name = "limit", type = Integer.class, description = "At most " + MAX_SEARCH_LIMIT)
		},
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = SearchResultResponse[].class))
	)
	public void search(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().authenticate(ctx);
		String query = text(ctx, "q");
		long limit = queryLong(ctx, "limit", 10, MAX_SEARCH_LIMIT);
		Map<String, RepositoryAccess> stored = this.stored(this.readable(principal, null, null));
		if (query.isEmpty() || stored.isEmpty()) {
			ctx.json(List.of());
			return;
		}
		List<SearchResultResponse> results = new ArrayList<>();
		String[] names = complete(stored);
		if (names.length > 0) {
			this.services.database().from(PACKAGE_VERSIONS).select(VERSION_REPOSITORY, VERSION_PACKAGE)
				.where(SqlCondition.allOf(Sql.in(VERSION_REPOSITORY, names), Conditions.containsIgnoreCase(VERSION_PACKAGE, query)))
				.distinct().orderBy(VERSION_PACKAGE.ascending(), VERSION_REPOSITORY.ascending()).limit(limit).fetch()
				.forEach(row -> results.add(new SearchResultResponse(stored.get(row.first()).repository().reference(), stored.get(row.first()).repository().type(), row.second())));
		}
		for (RepositoryAccess access : partial(stored)) {
			for (String name : this.services.packages().packageNames(access.repository().id(), query, 0, Long.MAX_VALUE)) {
				if (access.allowsPackage(AccessLevel.READ, name)) {
					results.add(new SearchResultResponse(access.repository().reference(), access.repository().type(), name));
				}
			}
		}
		ctx.json(page(results.stream().sorted(Comparator.comparing(SearchResultResponse::name).thenComparing(SearchResultResponse::repository)).toList(), 0, limit));
	}
	
	@OpenApi(
		summary = "Get one package of a repository with its versions, tags and files",
		operationId = "getPackage",
		path = "/api/repositories/{type}/{name}/packages/{package}",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = {
			@OpenApiParam(name = "type", required = true),
			@OpenApiParam(name = "name", required = true),
			@OpenApiParam(name = "package", required = true, description = "The package name, a slash (npm scopes) is sent encoded")
		},
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = PackageDetailResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void pkg(@NonNull Context ctx) throws Exception {
		RepositoryAccess access = this.readableRepository(ctx);
		RepositoryEntity repository = access.repository();
		String name = ctx.pathParam("package");
		// A package the caller may not read is answered like a missing one
		List<PackageVersionEntity> versions = !access.allowsPackage(AccessLevel.READ, name) ? List.of() : this.services.packages().versions(repository.id(), name).stream()
			.filter(version -> access.allowsVersion(AccessLevel.READ, name, version.version()))
			.toList();
		if (versions.isEmpty()) {
			throw HttpError.notFound("No such package: " + name);
		}
		Set<String> visible = versions.stream().map(PackageVersionEntity::version).collect(Collectors.toSet());
		List<FileEntity> files = this.services.artifacts().listByPackage(repository.id(), name).stream().filter(file -> access.allowsFile(AccessLevel.READ, file)).toList();
		Map<String, DownloadStats> downloads = new HashMap<>(this.services.downloads().versions(repository.id(), List.of(name)).getOrDefault(name, Map.of()));
		downloads.keySet().retainAll(visible);
		Map<String, String> tags = new LinkedHashMap<>(this.services.packages().tags(repository.id(), name));
		tags.values().retainAll(visible);
		DownloadStats total = DownloadStatisticsService.total(downloads);
		VulnerabilityService.Overview vulnerabilities = this.services.vulnerabilities().overview(repository.id(), List.of(name));
		ctx.json(new PackageDetailResponse(name, versions.stream()
			.map(version -> PackageResponse.VersionResponse.of(version, downloads.getOrDefault(version.version(), DownloadStats.NONE), vulnerabilities.version(name, version.version()))).toList(),
			tags, fileResponses(this.services, files), total.count(), total.lastDownloadedAt(), vulnerabilities.pkg(name, visible)));
	}
	
	@OpenApi(
		summary = "List the direct content of a folder of a repository",
		operationId = "listTree",
		path = "/api/repositories/{type}/{name}/tree",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		queryParams = @OpenApiParam(name = "prefix", description = "The folder with a trailing slash, empty for the root"),
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = TreeResponse.class))
	)
	public void tree(@NonNull Context ctx) throws Exception {
		RepositoryAccess access = this.readableRepository(ctx);
		String prefix = text(ctx, "prefix");
		if (!prefix.isEmpty() && !prefix.endsWith("/")) {
			prefix += "/";
		}
		var listing = access.allows(AccessLevel.READ) ? this.services.artifacts().listDirectory(access.repository().id(), prefix)
			: this.services.artifacts().listDirectory(access.repository().id(), prefix, file -> access.allowsFile(AccessLevel.READ, file));
		List<String> folders = listing.directories().stream().map(folder -> folder.endsWith("/") ? folder.substring(0, folder.length() - 1) : folder).toList();
		ctx.json(new TreeResponse(prefix, folders, fileResponses(this.services, listing.files())));
	}
	
	@OpenApi(
		summary = "The README and the LICENSE of a package version, or of a folder of a generic repository",
		description = "The documents are extracted from the files of the version on the first request and kept until its files change, "
			+ "the format is markdown for Markdown files and text for everything else, a document longer than 256 KiB is cut off",
		operationId = "getDocuments",
		path = "/api/repositories/{type}/{name}/documents",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		queryParams = {
			@OpenApiParam(name = "package", description = "The package, required except for generic repositories"),
			@OpenApiParam(name = "version", description = "The version, required except for generic repositories"),
			@OpenApiParam(name = "path", description = "The folder of a generic repository, empty for the root")
		},
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = DocumentsResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void documents(@NonNull Context ctx) throws Exception {
		RepositoryAccess access = this.readableRepository(ctx);
		RepositoryEntity repository = access.repository();
		RepositoryType type = access.type();
		if (type == RepositoryType.GENERIC) {
			String prefix = text(ctx, "path");
			while (prefix.startsWith("/")) {
				prefix = prefix.substring(1);
			}
			if (!prefix.isEmpty() && !prefix.endsWith("/")) {
				prefix += "/";
			}
			var listing = access.allows(AccessLevel.READ) ? this.services.artifacts().listDirectory(repository.id(), prefix)
				: this.services.artifacts().listDirectory(repository.id(), prefix, file -> access.allowsFile(AccessLevel.READ, file));
			ctx.json(DocumentsResponse.of(PackageDocuments.folder(listing.files(), this.services.artifacts().blobStore())));
			return;
		}
		String name = text(ctx, "package");
		String version = text(ctx, "version");
		if (name.isEmpty() || version.isEmpty()) {
			throw HttpError.badRequest("Missing query parameter package or version");
		}
		PackageVersionEntity entity = access.allowsVersion(AccessLevel.READ, name, version) ? this.services.packages().get(repository.id(), name, version) : null;
		if (entity == null) {
			throw HttpError.notFound("No such version: " + name + " " + version);
		}
		List<FileEntity> files = this.services.artifacts().listByVersion(repository.id(), name, version);
		List<FileEntity> visible = files.stream().filter(file -> access.allowsFile(AccessLevel.READ, file)).toList();
		DocumentService.Documents documents;
		if (visible.size() == files.size()) {
			documents = this.services.documents().documents(repository.id(), name, version, files, () -> PackageDocuments.extract(type, entity, files, this.services.artifacts().blobStore()));
		} else {
			// The documents of files the caller may not read are not shown, the stored documents belong to all files
			documents = PackageDocuments.extract(type, entity, visible, this.services.artifacts().blobStore());
		}
		ctx.json(DocumentsResponse.of(documents));
	}
	
	@OpenApi(
		summary = "Create a single use download ticket for one path, the path can then be fetched once within a minute with ?ticket=",
		description = "Lets a browser download with a plain link that streams to disk, the ticket grants at most READ access to exactly that path. "
			+ "Paths of the management api are refused, except /api/backups/{id}/download for an administrator",
		operationId = "createDownloadTicket",
		path = "/api/downloads",
		methods = HttpMethod.POST,
		tags = "Browse",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = DownloadRequest.class)),
		responses = @OpenApiResponse(status = "201", content = @OpenApiContent(from = DownloadResponse.class))
	)
	public void download(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAuthenticated(ctx, "Basic realm=\"artifactory\"");
		DownloadRequest request = ctx.bodyAsClass(DownloadRequest.class);
		String path = request.path();
		if (path == null || !path.startsWith("/") || path.contains("?") || path.contains("#") || path.length() > 4096 || !isNormalized(path)) {
			throw HttpError.badRequest("path must be the absolute path of a download");
		}
		if (isApi(path) && !(principal.isAdmin() && BACKUP_DOWNLOAD.matcher(path).matches())) {
			throw HttpError.badRequest("path must be the absolute path of a download");
		}
		String ticket = this.services.auth().createTicket(principal, path);
		ctx.status(201).json(new DownloadResponse(path + "?" + net.luis.artifactory.auth.AuthService.TICKET_PARAMETER + "=" + ticket));
	}
	
	/**
	 * Whether a raw path has no empty segment and no {@code .} or {@code ..} segment, also not percent-encoded or behind an encoded slash, and no path parameter.<br>
	 * The ticket is checked against the raw path but the server routes the normalized one, {@code /ui/../api/me} would otherwise pass the check of the management api.
	 * An encoded slash itself is allowed, npm sends scoped package names with one.<br>
	 */
	static boolean isNormalized(@NonNull String path) {
		for (String segment : path.substring(1).split("/", -1)) {
			String decoded;
			try {
				decoded = Requests.decode(segment);
			} catch (IllegalArgumentException e) {
				return false;
			}
			if (decoded.isEmpty() || decoded.indexOf(';') >= 0) {
				return false;
			}
			for (String part : decoded.split("[/\\\\]", -1)) {
				if (".".equals(part) || "..".equals(part)) {
					return false;
				}
			}
		}
		return true;
	}
	
	/**
	 * Whether the path names the management api, compared on the decoded first segment and without case.<br>
	 */
	static boolean isApi(@NonNull String path) {
		String first = Requests.decode(path.substring(1).split("/", 2)[0]);
		return first.split("[/\\\\]", 2)[0].equalsIgnoreCase("api");
	}
	
	/**
	 * Requires read access to at least a part of the repository of the request, the content is filtered by the returned access.<br>
	 */
	@NonNull
	private RepositoryAccess readableRepository(@NonNull Context ctx) throws Exception {
		RepositoryEntity repository = this.services.repositories().require(ctx.pathParam("type"), ctx.pathParam("name"));
		return this.services.auth().authorizeAny(ctx, repository, AccessLevel.READ, "Basic realm=\"" + repository.name() + "\"");
	}
	
	/**
	 * One package of the package list with its number of versions and its last publication.<br>
	 */
	private record PackageRow(@NonNull String repository, @NonNull String name, long versions, @Nullable Instant updated) {}
	
	/**
	 * The files and versions of a repository the caller may read.<br>
	 */
	private record Content(@NonNull List<FileEntity> files, @NonNull List<PackageVersionEntity> versions) {}
	
	/**
	 * @param path The raw (percent-encoded) path of the file, e.g. {@code /maven/releases/net/example/lib/1.0/lib-1.0.jar}
	 */
	public record DownloadRequest(@Nullable String path) {}
	
	/**
	 * @param url The path with the ticket, valid for one request within a minute
	 */
	public record DownloadResponse(@NonNull String url) {}
}
