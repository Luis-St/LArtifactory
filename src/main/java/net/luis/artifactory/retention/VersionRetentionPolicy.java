package net.luis.artifactory.retention;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Which versions of a package of a local repository the job {@code version-retention} deletes.<br>
 * <p>
 *     The last versions are the most recently uploaded ones. A version is deleted once it is not among the last {@code keepLast} versions and older than {@code maxAge},
 *     with only one of the two set that one alone decides, with none set nothing is deleted.
 *     Maven snapshot versions ({@code -SNAPSHOT}) follow their own rules instead: their timestamped builds beyond the last {@code snapshotBuilds} are deleted,
 *     and a snapshot version without a new build for {@code snapshotMaxAge} is deleted as a whole.
 * </p>
 * A version is never deleted if
 * <ul>
 *     <li>it is the newest version of its package, the most recently uploaded one and the highest one by the version order of the format
 *     (for Maven separately among the releases and among the snapshots)</li>
 *     <li>a tag points to it, e.g. an npm dist tag like {@code latest}</li>
 *     <li>it matches one of the {@code keepPatterns}</li>
 * </ul>
 * The newest build of a snapshot version is never deleted either, a snapshot version always keeps at least one build.<br>
 *
 * @param keepLast The number of most recent versions that are kept, 0 for no limit
 * @param maxAge The age after which a version is deleted, null for no limit
 * @param keepPatterns The versions that are always kept
 * @param snapshotBuilds The number of most recent timestamped builds kept per Maven snapshot version, 0 to keep all
 * @param snapshotMaxAge The time without a new build after which a Maven snapshot version is deleted, null for no limit
 * @param dryRun Whether the job only reports what it would delete
 */
public record VersionRetentionPolicy(int keepLast, @Nullable Duration maxAge, @NonNull VersionPatterns keepPatterns, int snapshotBuilds, @Nullable Duration snapshotMaxAge, boolean dryRun) {

	public static final long DEFAULT_KEEP_LAST = 10;
	public static final long MAX_KEEP_LAST = 10_000;
	public static final long DEFAULT_MAX_AGE_DAYS = 0;
	public static final long MAX_AGE_DAYS = 36_500;
	public static final long DEFAULT_SNAPSHOT_BUILDS = 3;
	public static final long MAX_SNAPSHOT_BUILDS = 1_000;
	public static final long DEFAULT_SNAPSHOT_MAX_AGE_DAYS = 30;
	public static final String SNAPSHOT_SUFFIX = "-SNAPSHOT";

	public VersionRetentionPolicy {
		Objects.requireNonNull(keepPatterns, "Keep patterns must not be null");
		if (keepLast < 0 || keepLast > MAX_KEEP_LAST) {
			throw new IllegalArgumentException("The number of kept versions must be between 0 and " + MAX_KEEP_LAST);
		}
		if (snapshotBuilds < 0 || snapshotBuilds > MAX_SNAPSHOT_BUILDS) {
			throw new IllegalArgumentException("The number of kept snapshot builds must be between 0 and " + MAX_SNAPSHOT_BUILDS);
		}
		checkAge(maxAge, "maximum age of a version");
		checkAge(snapshotMaxAge, "maximum age of a snapshot version");
	}

	private static void checkAge(@Nullable Duration age, @NonNull String name) {
		if (age != null && (age.toDays() < 1 || age.toDays() > MAX_AGE_DAYS)) {
			throw new IllegalArgumentException("The " + name + " must be between 1 and " + MAX_AGE_DAYS + " days");
		}
	}

	@NonNull
	public static Builder builder() {
		return new Builder();
	}

	public static boolean isSnapshot(@NonNull String version) {
		return version.endsWith(SNAPSHOT_SUFFIX);
	}

	/**
	 * Selects the versions of one package that are deleted as a whole.<br>
	 *
	 * @param versions The versions of the package
	 * @param order The version order of the format, the highest version is kept, null if the format has none and only the most recent version is kept
	 * @param maven Whether the package is a Maven artifact, its snapshot versions then follow the snapshot rules
	 * @param now The time the age is measured against
	 * @return The versions to delete, oldest first
	 */
	@NonNull
	public List<Version> selectVersions(@NonNull Collection<Version> versions, @Nullable Comparator<String> order, boolean maven, @NonNull Instant now) {
		Objects.requireNonNull(versions, "Versions must not be null");
		Objects.requireNonNull(now, "Now must not be null");
		List<Version> selected = new ArrayList<>();
		if (maven) {
			selected.addAll(this.selectReleases(versions.stream().filter(version -> !isSnapshot(version.version())).toList(), order, now));
			selected.addAll(this.selectSnapshots(versions.stream().filter(version -> isSnapshot(version.version())).toList(), order, now));
		} else {
			selected.addAll(this.selectReleases(List.copyOf(versions), order, now));
		}
		return selected.stream().sorted(Comparator.comparing(Version::createdAt).thenComparing(Version::version)).toList();
	}

	/**
	 * Selects the versions of one package whose files are deleted per group, for a format whose versions span several groups,
	 * e.g. the distributions and components of a Debian repository.<br>
	 * Every group is evaluated on its own with the files it contains, so a version is only deleted from the groups where it falls out of retention
	 * and a package never disappears from a group because a newer version exists in another one.
	 * The time a version was uploaded to a group is its first file in the group.<br>
	 *
	 * @param files The files of the versions of the package with their group
	 * @param tagged The versions a tag points to, they are kept in every group
	 * @param order The version order of the format, null if only the upload order counts
	 * @param now The time the age is measured against
	 * @return The versions to delete per group, ordered by group and then oldest first
	 */
	@NonNull
	public List<GroupedVersion> selectGrouped(@NonNull Collection<GroupedFile> files, @NonNull Set<String> tagged, @Nullable Comparator<String> order, @NonNull Instant now) {
		Objects.requireNonNull(files, "Files must not be null");
		Objects.requireNonNull(tagged, "Tagged versions must not be null");
		Map<String, Map<String, List<GroupedFile>>> groups = new TreeMap<>();
		for (GroupedFile file : files) {
			groups.computeIfAbsent(file.group(), _ -> new LinkedHashMap<>()).computeIfAbsent(file.version(), _ -> new ArrayList<>()).add(file);
		}
		List<GroupedVersion> selected = new ArrayList<>();
		for (Map.Entry<String, Map<String, List<GroupedFile>>> group : groups.entrySet()) {
			List<Version> versions = new ArrayList<>();
			for (Map.Entry<String, List<GroupedFile>> version : group.getValue().entrySet()) {
				Instant first = version.getValue().stream().map(GroupedFile::createdAt).min(Comparator.naturalOrder()).orElseThrow();
				Instant last = version.getValue().stream().map(GroupedFile::createdAt).max(Comparator.naturalOrder()).orElseThrow();
				long size = version.getValue().stream().mapToLong(GroupedFile::size).sum();
				versions.add(new Version(version.getKey(), first, last, size, tagged.contains(version.getKey())));
			}
			for (Version version : this.selectVersions(versions, order, false, now)) {
				selected.add(new GroupedVersion(group.getKey(), version));
			}
		}
		return selected;
	}
	
	/**
	 * Selects the timestamped builds of one Maven snapshot version that are deleted, the most recent builds by build number are kept.<br>
	 *
	 * @param builds The timestamped builds of the snapshot version
	 * @return The builds to delete, oldest first
	 */
	@NonNull
	public List<SnapshotBuild> selectBuilds(@NonNull Collection<SnapshotBuild> builds) {
		Objects.requireNonNull(builds, "Builds must not be null");
		if (this.snapshotBuilds == 0 || builds.size() <= this.snapshotBuilds) {
			return List.of();
		}
		List<SnapshotBuild> newestFirst = builds.stream().sorted(Comparator.comparingInt(SnapshotBuild::buildNumber).thenComparing(SnapshotBuild::timestamp).reversed()).toList();
		return newestFirst.subList(this.snapshotBuilds, newestFirst.size()).reversed();
	}

	@NonNull
	private List<Version> selectReleases(@NonNull List<Version> versions, @Nullable Comparator<String> order, @NonNull Instant now) {
		if (this.keepLast == 0 && this.maxAge == null) {
			return List.of();
		}
		Set<String> protectedVersions = this.protectedVersions(versions, order);
		if (protectedVersions == null) {
			return List.of();
		}
		Instant threshold = this.maxAge == null ? null : now.minus(this.maxAge);
		List<Version> newestFirst = versions.stream().sorted(Comparator.comparing(Version::createdAt).thenComparing(Version::version).reversed()).toList();
		List<Version> selected = new ArrayList<>();
		for (int i = 0; i < newestFirst.size(); i++) {
			Version version = newestFirst.get(i);
			boolean beyondLast = this.keepLast == 0 || i >= this.keepLast;
			boolean tooOld = threshold == null || version.createdAt().isBefore(threshold);
			if (beyondLast && tooOld && !protectedVersions.contains(version.version())) {
				selected.add(version);
			}
		}
		return selected;
	}

	@NonNull
	private List<Version> selectSnapshots(@NonNull List<Version> versions, @Nullable Comparator<String> order, @NonNull Instant now) {
		if (this.snapshotMaxAge == null) {
			return List.of();
		}
		Set<String> protectedVersions = this.protectedVersions(versions, order);
		if (protectedVersions == null) {
			return List.of();
		}
		Instant threshold = now.minus(this.snapshotMaxAge);
		return versions.stream().filter(version -> version.lastBuildAt().isBefore(threshold) && !protectedVersions.contains(version.version())).toList();
	}

	/**
	 * The versions that are never deleted: the newest ones, the tagged ones and the ones matching a keep pattern.<br>
	 *
	 * @return The protected versions, null if the version order failed and every version has to be kept
	 */
	@Nullable
	private Set<String> protectedVersions(@NonNull List<Version> versions, @Nullable Comparator<String> order) {
		Set<String> result = new HashSet<>();
		if (versions.isEmpty()) {
			return result;
		}
		versions.stream().max(Comparator.comparing(Version::createdAt).thenComparing(Version::version)).ifPresent(version -> result.add(version.version()));
		if (order != null) {
			try {
				// Versions the order ranks equal (e.g. 1.0.0+a and 1.0.0+b) are all the highest one
				String highest = versions.stream().map(Version::version).max(order).orElseThrow();
				for (Version version : versions) {
					if (order.compare(version.version(), highest) == 0) {
						result.add(version.version());
					}
				}
			} catch (RuntimeException e) {
				// A version the order can not compare, which version is the highest is unknown
				return null;
			}
		}
		for (Version version : versions) {
			if (version.tagged() || this.keepPatterns.matches(version.version())) {
				result.add(version.version());
			}
		}
		return result;
	}

	/**
	 * A version of a package.<br>
	 *
	 * @param version The version
	 * @param createdAt When the version was uploaded
	 * @param lastBuildAt When the last file of the version was uploaded, for a Maven snapshot version its last build, at least the creation time
	 * @param size The size of all files of the version in bytes
	 * @param tagged Whether a tag points to the version
	 */
	public record Version(@NonNull String version, @NonNull Instant createdAt, @NonNull Instant lastBuildAt, long size, boolean tagged) {

		public Version {
			Objects.requireNonNull(version, "Version must not be null");
			Objects.requireNonNull(createdAt, "Creation time must not be null");
			Objects.requireNonNull(lastBuildAt, "Time of the last build must not be null");
		}
	}

	/**
	 * A file of a version in a group, e.g. a Debian package in a distribution and component.<br>
	 *
	 * @param version The version of the file
	 * @param group The group of the file, e.g. {@code bookworm/main}
	 * @param createdAt When the file was uploaded
	 * @param size The size of the file in bytes
	 */
	public record GroupedFile(@NonNull String version, @NonNull String group, @NonNull Instant createdAt, long size) {
		
		public GroupedFile {
			Objects.requireNonNull(version, "Version must not be null");
			Objects.requireNonNull(group, "Group must not be null");
			Objects.requireNonNull(createdAt, "Creation time must not be null");
		}
	}
	
	/**
	 * A version whose files in a group are deleted.<br>
	 *
	 * @param group The group, e.g. {@code bookworm/main}
	 * @param version The version as it is in the group
	 */
	public record GroupedVersion(@NonNull String group, @NonNull Version version) {
		
		public GroupedVersion {
			Objects.requireNonNull(group, "Group must not be null");
			Objects.requireNonNull(version, "Version must not be null");
		}
	}
	
	/**
	 * A timestamped build of a Maven snapshot version with all its files (classifiers, checksums, signatures).<br>
	 *
	 * @param timestamp The timestamp of the build, e.g. {@code 20260101.120000}
	 * @param buildNumber The build number
	 * @param size The size of all files of the build in bytes
	 * @param paths The paths of the files of the build
	 */
	public record SnapshotBuild(@NonNull String timestamp, int buildNumber, long size, @NonNull List<String> paths) {

		public SnapshotBuild {
			Objects.requireNonNull(timestamp, "Timestamp must not be null");
			paths = List.copyOf(paths);
		}

		/**
		 * The name of the build as Maven writes it into the file names, e.g. {@code 20260101.120000-3}.<br>
		 */
		@NonNull
		public String name() {
			return this.timestamp + "-" + this.buildNumber;
		}
	}

	public static final class Builder {

		private int keepLast = (int) DEFAULT_KEEP_LAST;
		private Duration maxAge;
		private VersionPatterns keepPatterns = VersionPatterns.NONE;
		private int snapshotBuilds = (int) DEFAULT_SNAPSHOT_BUILDS;
		private Duration snapshotMaxAge = Duration.ofDays(DEFAULT_SNAPSHOT_MAX_AGE_DAYS);
		private boolean dryRun = true;

		private Builder() {}

		private static int count(long value, long max, @NonNull String name) {
			if (value < 0 || value > max) {
				throw new IllegalArgumentException("The number of " + name + " must be between 0 and " + max);
			}
			return (int) value;
		}

		@Nullable
		private static Duration days(long days, @NonNull String name) {
			if (days < 0 || days > MAX_AGE_DAYS) {
				throw new IllegalArgumentException("The " + name + " must be between 0 and " + MAX_AGE_DAYS + " days");
			}
			return days == 0 ? null : Duration.ofDays(days);
		}

		/**
		 * The number of most recent versions kept per package, {@value #DEFAULT_KEEP_LAST} by default, 0 for no limit.<br>
		 */
		@NonNull
		public Builder keepLast(long count) {
			this.keepLast = count(count, MAX_KEEP_LAST, "kept versions");
			return this;
		}

		/**
		 * The age in days after which a version is deleted, 0 (the default) for no limit.<br>
		 */
		@NonNull
		public Builder maxAgeDays(long days) {
			this.maxAge = days(days, "maximum age of a version");
			return this;
		}

		/**
		 * The glob patterns of the versions that are always kept, separated by commas or line breaks.<br>
		 *
		 * @throws IllegalArgumentException If the patterns are not valid
		 */
		@NonNull
		public Builder keepPatterns(@Nullable String patterns) {
			this.keepPatterns = VersionPatterns.parse(patterns);
			return this;
		}

		/**
		 * The number of most recent timestamped builds kept per Maven snapshot version, {@value #DEFAULT_SNAPSHOT_BUILDS} by default, 0 to keep all.<br>
		 */
		@NonNull
		public Builder snapshotBuilds(long count) {
			this.snapshotBuilds = count(count, MAX_SNAPSHOT_BUILDS, "kept snapshot builds");
			return this;
		}

		/**
		 * The days without a new build after which a Maven snapshot version is deleted, {@value #DEFAULT_SNAPSHOT_MAX_AGE_DAYS} by default, 0 for no limit.<br>
		 */
		@NonNull
		public Builder snapshotMaxAgeDays(long days) {
			this.snapshotMaxAge = days(days, "maximum age of a snapshot version");
			return this;
		}

		/**
		 * Whether the job only reports what it would delete, true by default because deleting is destructive.<br>
		 */
		@NonNull
		public Builder dryRun(boolean dryRun) {
			this.dryRun = dryRun;
			return this;
		}

		@NonNull
		public VersionRetentionPolicy build() {
			return new VersionRetentionPolicy(this.keepLast, this.maxAge, this.keepPatterns, this.snapshotBuilds, this.snapshotMaxAge, this.dryRun);
		}
	}
}
