package net.luis.artifactory.retention;

import net.luis.artifactory.Services;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.handler.format.DebianHandler;
import net.luis.artifactory.handler.format.MavenHandler;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.scheduler.JobContext;
import net.luis.artifactory.scheduler.JobDefinition;
import net.luis.artifactory.scheduler.JobScheduler;
import net.luis.artifactory.settings.RepositoryScope;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.Versions;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * The job {@code version-retention}, it deletes old versions of the packages of local repositories, see {@link VersionRetentionPolicy}.<br>
 * <p>
 *     Each package is checked and cleaned in one transaction, its versions are locked for update before the tags and files are read,
 *     so a tag can not be set on a version while it is deleted and an upload that changed the files of a selected version makes the job skip that version.
 *     The uploads and deletes of a Debian repository are serialized with the job by the repository lock of the Debian handler.
 *     A version is deleted with its files like {@code DELETE /api/repositories/{type}/{name}/packages}, with the audit log entries and webhooks of a deleted package version and its files.
 *     The versions of a Debian repository are evaluated per distribution and component, a version file is only deleted from the distributions where it falls out of retention.
 *     The derived content of every format (Maven metadata, npm packuments, the PyPI simple index, NuGet registrations, Cargo index lines, Debian indexes, Go version lists)
 *     is generated from the stored versions, so it no longer lists a deleted version right after the commit.
 *     A timestamped Maven snapshot build is deleted file by file like a delete through the Maven api.
 * </p>
 * <p>
 *     The job applies to local repositories with package versions, generic repositories have none and the manifests of OCI repositories are cleaned up by {@link OciUntaggedCleanupJob}.
 * </p>
 */
public final class VersionRetentionJob {

	public static final String NAME = "version-retention";
	public static final String LABEL = "Version retention";
	public static final RepositoryScope SCOPE = RepositoryScope.of(RepositoryClass.LOCAL).excludingTypes(RepositoryType.GENERIC, RepositoryType.OCI);
	public static final RepositoryScope MAVEN_SCOPE = RepositoryScope.ALL.types(RepositoryType.MAVEN);
	public static final Setting<Boolean> DRY_RUN = Setting.flag(JobScheduler.dryRunKey(NAME), LABEL, "Dry run",
		"Only report in the job summary which versions would be deleted, nothing is deleted", true);
	public static final Setting<Long> KEEP_LAST = Setting.number("jobs." + NAME + ".keep-last", LABEL, "Versions to keep",
		"The most recently uploaded versions of each package that are always kept, 0 for no limit, with a maximum age only versions beyond these and older than it are deleted",
		VersionRetentionPolicy.DEFAULT_KEEP_LAST, 0, VersionRetentionPolicy.MAX_KEEP_LAST, "versions");
	public static final Setting<Long> MAX_AGE = Setting.number("jobs." + NAME + ".max-age", LABEL, "Maximum age",
		"Days since the upload after which a version is deleted, 0 for no limit", VersionRetentionPolicy.DEFAULT_MAX_AGE_DAYS, 0, VersionRetentionPolicy.MAX_AGE_DAYS, "days");
	public static final Setting<String> KEEP_PATTERNS = Setting.text("jobs." + NAME + ".keep-patterns", LABEL, "Versions always kept",
		"Glob patterns of versions that are never deleted, separated by commas, e.g. 1.*, *-lts (* matches any characters, ? one character)", null, 1000, VersionPatterns::validate);
	public static final Setting<Long> SNAPSHOT_BUILDS = Setting.number("jobs." + NAME + ".snapshot-builds", LABEL, "Snapshot builds to keep",
		"The most recent timestamped builds kept per Maven snapshot version (-SNAPSHOT), 0 to keep all", VersionRetentionPolicy.DEFAULT_SNAPSHOT_BUILDS, 0,
		VersionRetentionPolicy.MAX_SNAPSHOT_BUILDS, "builds");
	public static final Setting<Long> SNAPSHOT_MAX_AGE = Setting.number("jobs." + NAME + ".snapshot-max-age", LABEL, "Snapshot maximum age",
		"Days without a new build after which a Maven snapshot version is deleted as a whole, 0 for no limit, the newest snapshot version is always kept",
		VersionRetentionPolicy.DEFAULT_SNAPSHOT_MAX_AGE_DAYS, 0, VersionRetentionPolicy.MAX_AGE_DAYS, "days");

	private VersionRetentionJob() {}

	@NonNull
	public static JobDefinition definition(@NonNull Services services) {
		Objects.requireNonNull(services, "Services must not be null");
		return JobDefinition.builder(NAME, LABEL, context -> run(services, context))
			.description("Deletes old package versions by the limits of the repository. "
				+ "It starts as a dry run that only reports, and never deletes the newest version, a tagged version or a version matching a keep pattern")
			.interval(Duration.ofDays(1))
			.perRepository(false, DRY_RUN, KEEP_LAST, MAX_AGE, KEEP_PATTERNS)
			.repositorySetting(SNAPSHOT_BUILDS, MAVEN_SCOPE)
			.repositorySetting(SNAPSHOT_MAX_AGE, MAVEN_SCOPE)
			.appliesTo(SCOPE)
			.build();
	}

	/**
	 * The version order of a format, null if it has none, only the most recently uploaded version then counts as the newest.<br>
	 */
	@Nullable
	public static Comparator<String> order(@Nullable RepositoryType type) {
		return switch (type) {
			case MAVEN -> Versions.MAVEN;
			case NPM, CARGO, NUGET -> Versions.SEMVER;
			case PYPI -> Versions.PEP440;
			case GO -> Versions.GO;
			case DEBIAN -> Versions.DEBIAN;
			case null, default -> null;
		};
	}

	@NonNull
	static String run(@NonNull Services services, @NonNull JobContext context) throws Exception {
		RetentionSummary summary = new RetentionSummary("versions and snapshot builds");
		int changed = 0;
		for (RepositoryEntity repository : context.repositories()) {
			if (context.cancelled()) {
				break;
			}
			RepositoryType type = RepositoryType.byId(repository.type());
			// Defense in depth, the scope of the job only contains local repositories with package versions
			if (context.classOf(repository) != RepositoryClass.LOCAL || !SCOPE.includes(type, RepositoryClass.LOCAL)) {
				continue;
			}
			VersionRetentionPolicy policy;
			try {
				policy = policy(context, repository.id(), type);
			} catch (IllegalArgumentException e) {
				RetentionJobs.skipped(summary, repository, e);
				continue;
			}
			summary.repository(repository.reference(), policy.dryRun());
			for (String packageName : services.packages().packageNames(repository.id())) {
				if (context.cancelled()) {
					break;
				}
				changed += clean(services, context, repository, type, packageName, policy, summary);
			}
		}
		if (changed > 0) {
			summary.note("Skipped " + changed + " versions that were changed while the job ran, they are checked again in the next run");
		}
		return summary.toString();
	}
	
	/**
	 * Builds the policy of a repository from its settings.<br>
	 * The keep patterns are read as stored, a stored value that is no longer valid would otherwise fall back to keeping no pattern at all.<br>
	 *
	 * @throws IllegalArgumentException If the settings do not form a valid policy
	 */
	@NonNull
	static VersionRetentionPolicy policy(@NonNull JobContext context, @NonNull String name, @Nullable RepositoryType type) throws SqlException {
		String patterns = context.storedRepositorySetting(name, KEEP_PATTERNS);
		VersionRetentionPolicy.Builder builder = VersionRetentionPolicy.builder()
			.keepLast(Objects.requireNonNullElse(context.repositorySetting(name, KEEP_LAST), VersionRetentionPolicy.DEFAULT_KEEP_LAST))
			.maxAgeDays(Objects.requireNonNullElse(context.repositorySetting(name, MAX_AGE), VersionRetentionPolicy.DEFAULT_MAX_AGE_DAYS))
			.keepPatterns(patterns == null ? KEEP_PATTERNS.defaultValue() : patterns)
			.dryRun(!Boolean.FALSE.equals(context.repositorySetting(name, DRY_RUN)));
		if (type == RepositoryType.MAVEN) {
			builder.snapshotBuilds(Objects.requireNonNullElse(context.repositorySetting(name, SNAPSHOT_BUILDS), VersionRetentionPolicy.DEFAULT_SNAPSHOT_BUILDS))
				.snapshotMaxAgeDays(Objects.requireNonNullElse(context.repositorySetting(name, SNAPSHOT_MAX_AGE), VersionRetentionPolicy.DEFAULT_SNAPSHOT_MAX_AGE_DAYS));
		}
		return builder.build();
	}
	
	/**
	 * The group of a Debian package file, its distribution and component as the indexes group them, read from its metadata or its pool path.<br>
	 */
	@NonNull
	static String debianGroup(@NonNull FileEntity file) {
		String distribution = null;
		String component = null;
		if (file.metadata() != null) {
			try {
				JsonNode metadata = Json.parseObject(file.metadata());
				distribution = Json.text(metadata, "distribution");
				component = Json.text(metadata, "component");
			} catch (RuntimeException ignored) {
				// The pool path names them as well
			}
		}
		String[] segments = file.path().split("/");
		if (distribution == null && segments.length > 3 && "pool".equals(segments[0])) {
			distribution = segments[1];
			component = component == null ? segments[2] : component;
		}
		return Objects.requireNonNullElse(distribution, "") + "/" + Objects.requireNonNullElse(component, "");
	}
	
	/**
	 * Cleans one package, the uploads and deletes of a Debian repository wait meanwhile.<br>
	 *
	 * @return The number of selected versions that were skipped because their files changed since they were selected
	 */
	private static int clean(@NonNull Services services, @NonNull JobContext context, @NonNull RepositoryEntity repository, @Nullable RepositoryType type, @NonNull String packageName,
							 @NonNull VersionRetentionPolicy policy, @NonNull RetentionSummary summary) throws Exception {
		if (type == RepositoryType.DEBIAN && !policy.dryRun()) {
			synchronized (DebianHandler.repositoryLock(repository.id())) {
				return cleanPackage(services, context, repository, type, packageName, policy, summary);
			}
		}
		return cleanPackage(services, context, repository, type, packageName, policy, summary);
	}
	
	/**
	 * Cleans one package in one transaction, the summary is only updated once the transaction was committed.<br>
	 * Without a dry run the versions of the package are locked for update first, so no tag can be set on them until the transaction ends,
	 * and the tags are read after the lock. Before a version is deleted its files are read again, a version whose files changed since it was selected
	 * (e.g. an upload added a file) is skipped in this run. Files are deleted by path, so a file uploaded concurrently is never deleted with the version,
	 * and the version itself is only deleted once none of its files is left.<br>
	 */
	private static int cleanPackage(@NonNull Services services, @NonNull JobContext context, @NonNull RepositoryEntity repository, @Nullable RepositoryType type, @NonNull String packageName,
									@NonNull VersionRetentionPolicy policy, @NonNull RetentionSummary summary) throws Exception {
		String name = repository.id();
		boolean maven = type == RepositoryType.MAVEN;
		boolean debian = type == RepositoryType.DEBIAN;
		Instant now = Instant.now();
		return services.artifacts().transaction(work -> {
			List<PackageVersionEntity> entities = policy.dryRun() ? services.packages().versions(work, name, packageName) : services.packages().lockVersions(work, name, packageName);
			Set<String> tagged = new HashSet<>(services.packages().tags(work, name, packageName).values());
			Map<String, List<FileEntity>> files = new HashMap<>();
			for (FileEntity file : services.artifacts().listByPackage(work, name, packageName)) {
				if (file.version() != null) {
					files.computeIfAbsent(file.version(), _ -> new ArrayList<>()).add(file);
				}
			}
			
			// The units to delete: the files of a version in a group, the group is empty for every format but Debian
			List<Unit> units = new ArrayList<>();
			if (debian) {
				Set<String> known = new HashSet<>();
				entities.forEach(entity -> known.add(entity.version()));
				List<VersionRetentionPolicy.GroupedFile> grouped = new ArrayList<>();
				for (FileEntity file : files.values().stream().flatMap(List::stream).filter(file -> known.contains(file.version())).toList()) {
					grouped.add(new VersionRetentionPolicy.GroupedFile(Objects.requireNonNull(file.version()), debianGroup(file), file.createdAt(), file.size()));
				}
				for (VersionRetentionPolicy.GroupedVersion selected : policy.selectGrouped(grouped, tagged, order(type), now)) {
					String version = selected.version().version();
					List<FileEntity> unitFiles = files.getOrDefault(version, List.of()).stream().filter(file -> debianGroup(file).equals(selected.group())).toList();
					units.add(new Unit(version, selected.group(), unitFiles, selected.version().size()));
				}
			} else {
				List<VersionRetentionPolicy.Version> versions = new ArrayList<>();
				for (PackageVersionEntity entity : entities) {
					List<FileEntity> versionFiles = files.getOrDefault(entity.version(), List.of());
					Instant lastBuild = versionFiles.stream().map(FileEntity::createdAt).max(Comparator.naturalOrder()).filter(time -> time.isAfter(entity.createdAt())).orElse(entity.createdAt());
					long size = versionFiles.stream().mapToLong(FileEntity::size).sum();
					versions.add(new VersionRetentionPolicy.Version(entity.version(), entity.createdAt(), lastBuild, size, tagged.contains(entity.version())));
				}
				for (VersionRetentionPolicy.Version version : policy.selectVersions(versions, order(type), maven, now)) {
					units.add(new Unit(version.version(), "", files.getOrDefault(version.version(), List.of()), version.size()));
				}
				if (maven) {
					Set<String> selected = new HashSet<>();
					units.forEach(unit -> selected.add(unit.version()));
					for (VersionRetentionPolicy.Version version : versions) {
						if (VersionRetentionPolicy.isSnapshot(version.version()) && !selected.contains(version.version())) {
							cleanBuilds(services, work, repository, packageName, version.version(), files.getOrDefault(version.version(), List.of()), policy, summary);
						}
					}
				}
			}
			
			int changed = 0;
			for (Unit unit : units) {
				String label = packageName + " " + unit.version() + (debian ? " (" + unit.group() + ")" : "");
				if (!policy.dryRun()) {
					if (!delete(services, context, work, repository, packageName, unit, debian)) {
						changed++;
						continue;
					}
				}
				work.afterCommit(() -> summary.deleted(repository.reference(), label, unit.size()));
			}
			return changed;
		});
	}
	
	/**
	 * Deletes the files of a selected version, and the version once none of its files is left, inside the transaction of its package.<br>
	 *
	 * @return false if the files of the version changed since it was selected or a tag points to it now, nothing is deleted then
	 */
	private static boolean delete(@NonNull Services services, @NonNull JobContext context, @NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String packageName,
								  @NonNull Unit unit, boolean debian) throws SqlException {
		String name = repository.id();
		// The versions are locked, a tag set before the lock was committed before the lock was granted and is visible here
		if (services.packages().tags(work, name, packageName).containsValue(unit.version())) {
			return false;
		}
		List<FileEntity> current = services.artifacts().listByVersion(work, name, packageName, unit.version()).stream()
			.filter(file -> !debian || debianGroup(file).equals(unit.group()))
			.toList();
		if (!fileStates(current).equals(fileStates(unit.files()))) {
			return false;
		}
		for (FileEntity file : unit.files()) {
			services.artifacts().delete(work, name, file.path());
		}
		if (services.artifacts().listByVersion(work, name, packageName, unit.version()).isEmpty() && services.packages().delete(work, name, packageName, unit.version())) {
			RetentionJobs.announce(services, work, repository, packageName + "@" + unit.version(), NAME, context);
		}
		return true;
	}
	
	@NonNull
	private static Set<ArtifactService.FileState> fileStates(@NonNull List<FileEntity> files) {
		Set<ArtifactService.FileState> states = new HashSet<>();
		files.forEach(file -> states.add(new ArtifactService.FileState(file.path(), file.sha256(), file.createdAt())));
		return states;
	}
	
	/**
	 * Deletes the old timestamped builds of a Maven snapshot version inside the transaction of its package.<br>
	 */
	private static void cleanBuilds(@NonNull Services services, @NonNull UnitOfWork work, @NonNull RepositoryEntity repository, @NonNull String packageName,
									@NonNull String version, @NonNull List<FileEntity> files, @NonNull VersionRetentionPolicy policy, @NonNull RetentionSummary summary) throws SqlException {
		Map<String, List<FileEntity>> byBuild = new LinkedHashMap<>();
		Map<String, MavenHandler.SnapshotName> names = new HashMap<>();
		for (FileEntity file : files) {
			MavenHandler.SnapshotName snapshot = MavenHandler.snapshotName(file.path());
			if (snapshot != null) {
				String key = snapshot.timestamp() + "-" + snapshot.buildNumber();
				byBuild.computeIfAbsent(key, _ -> new ArrayList<>()).add(file);
				names.put(key, snapshot);
			}
		}
		List<VersionRetentionPolicy.SnapshotBuild> builds = new ArrayList<>();
		for (Map.Entry<String, List<FileEntity>> entry : byBuild.entrySet()) {
			MavenHandler.SnapshotName snapshot = names.get(entry.getKey());
			builds.add(new VersionRetentionPolicy.SnapshotBuild(snapshot.timestamp(), snapshot.buildNumber(), entry.getValue().stream().mapToLong(FileEntity::size).sum(),
				entry.getValue().stream().map(FileEntity::path).toList()));
		}
		for (VersionRetentionPolicy.SnapshotBuild build : policy.selectBuilds(builds)) {
			if (!policy.dryRun()) {
				for (String path : build.paths()) {
					services.artifacts().delete(work, repository.id(), path);
				}
			}
			work.afterCommit(() -> summary.deleted(repository.reference(), packageName + " " + version + " build " + build.name(), build.size()));
		}
	}
	
	/**
	 * The files of a selected version in a group, deleted together.<br>
	 *
	 * @param group The distribution and component of a Debian version, empty for the other formats
	 * @param files The files of the version in the group when it was selected
	 * @param size The size of the files in bytes
	 */
	private record Unit(@NonNull String version, @NonNull String group, @NonNull List<FileEntity> files, long size) {}
}
