package net.luis.artifactory.handler.format;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * The parsed {@code Packages} indexes of remote Debian repositories, the files they list by pool path, sized by the number of listed files.<br>
 * <p>
 *     An install reads many indexes, one per component and architecture of every distribution, and they differ a lot in size.
 *     A limit by the number of indexes would either keep too few of them, every pool download would parse an index again,
 *     or allow too many large ones, so the limit counts the files of all kept indexes.
 *     The least recently used indexes are dropped once the files exceed it, the index added last is always kept, even if it alone exceeds it.
 * </p>
 *
 * @param <T> The type of what is kept per file
 */
final class PoolIndexCache<T> {

	private final long maxEntries;
	private final LinkedHashMap<String, Map<String, T>> indexes = new LinkedHashMap<>(16, 0.75f, true);
	private long entries;

	/**
	 * @param maxEntries The number of files of all kept indexes, more are dropped from the least recently used index on
	 */
	PoolIndexCache(long maxEntries) {
		this.maxEntries = maxEntries;
	}

	/**
	 * The key of an index, the sha256 of its uncompressed file if the {@code Release} lists one, otherwise the sha256 of its first compression.<br>
	 * Every compression of an index lists the same files, so all of them are parsed once under the same key.<br>
	 *
	 * @param variants The compressions of one index as the {@code Release} lists them, not empty
	 */
	@NonNull
	static String key(@NonNull String repository, @NonNull List<DebianIndex.Entry> variants) {
		String sha256 = variants.stream().filter(entry -> entry.path().endsWith("/Packages") && entry.sha256() != null).map(DebianIndex.Entry::sha256).findFirst()
			.orElse(Objects.requireNonNull(variants.getFirst().sha256(), "Index has no sha256"));
		return repository + "\0" + sha256;
	}

	/**
	 * The index with the key, null if it is not kept, it becomes the most recently used one.<br>
	 */
	synchronized @Nullable Map<String, T> get(@NonNull String key) {
		return this.indexes.get(key);
	}

	/**
	 * Keeps a parsed index and drops the least recently used ones until the files of all indexes fit.<br>
	 */
	synchronized void put(@NonNull String key, @NonNull Map<String, T> index) {
		Map<String, T> previous = this.indexes.put(key, index);
		this.entries += index.size() - (previous == null ? 0 : previous.size());
		Iterator<Map.Entry<String, Map<String, T>>> eldest = this.indexes.entrySet().iterator();
		while (this.entries > this.maxEntries && this.indexes.size() > 1) {
			this.entries -= eldest.next().getValue().size();
			eldest.remove();
		}
	}

	/**
	 * The number of kept indexes.<br>
	 */
	synchronized int size() {
		return this.indexes.size();
	}

	/**
	 * The number of files of all kept indexes.<br>
	 */
	synchronized long entries() {
		return this.entries;
	}
}
