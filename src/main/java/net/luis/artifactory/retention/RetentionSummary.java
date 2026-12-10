package net.luis.artifactory.retention;

import org.jspecify.annotations.NonNull;

import java.util.*;

/**
 * Collects what a retention job deleted, or in a dry run would delete, per repository and writes the summary of the run.<br>
 * The summary names the deleted items with their count and size, at most {@value #MAX_NAMES} names per repository,
 * because the stored summary of a run is limited and the audit log lists every deletion anyway.<br>
 */
public final class RetentionSummary {

	public static final int MAX_NAMES = 10;
	private static final String[] UNITS = { "B", "KB", "MB", "GB", "TB", "PB" };
	private final String noun;
	private final Map<String, Entry> repositories = new LinkedHashMap<>();
	private final List<String> notes = new ArrayList<>();

	/**
	 * @param noun What is deleted in the plural, e.g. {@code untagged manifests}
	 */
	public RetentionSummary(@NonNull String noun) {
		this.noun = Objects.requireNonNull(noun, "Noun must not be null");
	}

	/**
	 * Formats a size in bytes with binary units, e.g. {@code 1.5 MB}.<br>
	 */
	@NonNull
	public static String formatBytes(long bytes) {
		if (bytes < 1024) {
			return bytes + " B";
		}
		double value = bytes;
		int unit = 0;
		while (value >= 1024 && unit < UNITS.length - 1) {
			value /= 1024;
			unit++;
		}
		return String.format(Locale.ROOT, "%.1f %s", value, UNITS[unit]);
	}

	/**
	 * Starts a repository the job looks at, also if nothing is deleted in it.<br>
	 *
	 * @param dryRun Whether nothing is deleted in the repository, the summary then says what would be deleted
	 */
	public void repository(@NonNull String repository, boolean dryRun) {
		this.repositories.put(Objects.requireNonNull(repository, "Repository must not be null"), new Entry(dryRun));
	}

	/**
	 * Records a deleted item of a repository started with {@link #repository(String, boolean)}.<br>
	 *
	 * @param name The name of the item, e.g. {@code image@sha256:...} or {@code package 1.0.0}
	 * @param bytes The size of the item in bytes
	 */
	public void deleted(@NonNull String repository, @NonNull String name, long bytes) {
		Entry entry = Objects.requireNonNull(this.repositories.get(repository), "Repository " + repository + " was not started");
		entry.count++;
		entry.bytes += bytes;
		if (entry.names.size() < MAX_NAMES) {
			entry.names.add(name);
		}
	}

	/**
	 * Adds a remark to the summary, e.g. a repository that was skipped.<br>
	 */
	public void note(@NonNull String note) {
		this.notes.add(Objects.requireNonNull(note, "Note must not be null"));
	}

	/**
	 * The number of deleted items, without the items a dry run would delete.<br>
	 */
	public int deletedCount() {
		return this.repositories.values().stream().filter(entry -> !entry.dryRun).mapToInt(entry -> entry.count).sum();
	}

	/**
	 * The number of items the dry runs would delete.<br>
	 */
	public int plannedCount() {
		return this.repositories.values().stream().filter(entry -> entry.dryRun).mapToInt(entry -> entry.count).sum();
	}

	@NonNull
	@Override
	public String toString() {
		StringBuilder summary = new StringBuilder();
		if (this.repositories.isEmpty()) {
			summary.append("No repository has the job enabled");
		} else {
			List<String> totals = new ArrayList<>();
			this.total(false).ifPresent(totals::add);
			this.total(true).ifPresent(totals::add);
			String joined = String.join(", ", totals);
			summary.append(Character.toUpperCase(joined.charAt(0))).append(joined.substring(1));
			for (Map.Entry<String, Entry> repository : this.repositories.entrySet()) {
				Entry entry = repository.getValue();
				if (entry.count == 0) {
					continue;
				}
				summary.append(". ").append(repository.getKey()).append(entry.dryRun ? " (dry run): " : ": ").append(entry.count).append(" (").append(formatBytes(entry.bytes)).append(") ")
					.append(String.join(", ", entry.names));
				if (entry.count > entry.names.size()) {
					summary.append(" and ").append(entry.count - entry.names.size()).append(" more");
				}
			}
		}
		for (String note : this.notes) {
			summary.append(". ").append(note);
		}
		return summary.toString();
	}

	/**
	 * The totals of the repositories with or without a dry run, e.g. {@code deleted 3 untagged manifests (1.2 KB) in 1 repository}.<br>
	 */
	@NonNull
	private Optional<String> total(boolean dryRun) {
		List<Entry> entries = this.repositories.values().stream().filter(entry -> entry.dryRun == dryRun).toList();
		if (entries.isEmpty()) {
			return Optional.empty();
		}
		int count = entries.stream().mapToInt(entry -> entry.count).sum();
		long bytes = entries.stream().mapToLong(entry -> entry.bytes).sum();
		String repositories = entries.size() + (entries.size() == 1 ? " repository" : " repositories");
		return Optional.of((dryRun ? "dry run would delete " : "deleted ") + count + " " + this.noun + " (" + formatBytes(bytes) + ") in " + repositories);
	}

	private static final class Entry {

		private final boolean dryRun;
		private final List<String> names = new ArrayList<>();
		private int count;
		private long bytes;

		private Entry(boolean dryRun) {
			this.dryRun = dryRun;
		}
	}
}
