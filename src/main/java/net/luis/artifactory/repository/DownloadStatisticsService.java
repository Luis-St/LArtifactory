package net.luis.artifactory.repository;

import net.luis.artifactory.database.entity.DownloadStatsEntity;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingsService;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.SqlProvider;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import net.luis.utils.io.database.query.SqlAlias;
import net.luis.utils.io.database.query.util.SqlSetClause;
import net.luis.utils.io.database.query.util.SqlSetType;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

import static net.luis.artifactory.database.Tables.*;

/**
 * Counts the downloads of every stored file and when it was downloaded last.<br>
 * A download is only counted in memory, the counts are written in one batch every {@link #FLUSH_INTERVAL} and when the server stops,
 * because a write per download would make every download wait for the database and contend on the row of a popular file.<br>
 * The counts of a version and a package are the sums of their files and are computed when they are read.<br>
 */
public class DownloadStatisticsService {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(DownloadStatisticsService.class);
	public static final Setting<Boolean> ENABLED = Setting.flag("downloads.statistics", "Downloads", "Download statistics",
		"Count the downloads of every file, the counts are shown in the web ui and the browse api", true);
	public static final Duration FLUSH_INTERVAL = Duration.ofSeconds(10);
	/**
	 * Rows per statement, keeps the number of parameters of one statement far below the limit of the database.<br>
	 */
	private static final int BATCH_SIZE = 500;
	private final SqlDatabase database;
	private final SettingsService settings;
	private final DownloadCounter counter = new DownloadCounter();
	
	public DownloadStatisticsService(@NonNull SqlDatabase database, @NonNull SettingsService settings) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.settings = Objects.requireNonNull(settings, "Settings must not be null");
		settings.register(ENABLED);
	}
	
	@NonNull
	private static <T> List<List<T>> chunks(@NonNull List<T> values) {
		List<List<T>> chunks = new ArrayList<>();
		for (int i = 0; i < values.size(); i += BATCH_SIZE) {
			chunks.add(values.subList(i, Math.min(values.size(), i + BATCH_SIZE)));
		}
		return chunks;
	}
	
	@NonNull
	private static SqlCondition joinCondition() {
		return SqlCondition.allOf(Sql.equalTo(DOWNLOAD_REPOSITORY, FILE_REPOSITORY), Sql.equalTo(DOWNLOAD_PATH, FILE_PATH));
	}
	
	private static long number(Long value) {
		return value == null ? 0 : value;
	}
	
	/**
	 * Counts a download of a file, unless download statistics are disabled.<br>
	 */
	public void record(@NonNull FileEntity file) {
		if (Boolean.TRUE.equals(this.settings.get(ENABLED))) {
			this.counter.record(file.repository(), file.path(), Instant.now());
		}
	}
	
	/**
	 * Writes the downloads counted since the last flush, they are kept in memory if writing fails.<br>
	 *
	 * @return The number of files whose statistics were written
	 */
	public synchronized int flush() {
		Map<Key, DownloadStats> drained = this.counter.drain();
		if (drained.isEmpty()) {
			return 0;
		}
		List<DownloadStatsEntity> entities = drained.entrySet().stream()
			.map(entry -> new DownloadStatsEntity(entry.getKey().repository(), entry.getKey().name(), entry.getValue().count(), Objects.requireNonNull(entry.getValue().lastDownloadedAt())))
			.toList();
		try {
			this.database.inTransaction(transaction -> {
				// Adds the new downloads to the stored count, every key occurs once per batch because the counter sums them up
				List<SqlSetClause<DownloadStatsEntity, ?>> clauses = List.of(
					new SqlSetClause<>(DOWNLOAD_COUNT, DOWNLOAD_COUNT.of(SqlAlias.EXCLUDED), SqlSetType.INCREMENT),
					new SqlSetClause<>(DOWNLOAD_LAST_AT, DOWNLOAD_LAST_AT.of(SqlAlias.EXCLUDED), SqlSetType.EXPRESSION)
				);
				for (List<DownloadStatsEntity> chunk : chunks(entities)) {
					transaction.from(DOWNLOAD_STATS).upsert(chunk, List.of(DOWNLOAD_REPOSITORY, DOWNLOAD_PATH), clauses).execute();
				}
				return null;
			});
		} catch (Exception e) {
			this.counter.restore(drained);
			LOGGER.warn("Failed to store the download statistics of {} files, retrying with the next flush", drained.size(), e);
			return 0;
		}
		return entities.size();
	}
	
	/**
	 * The statistics of the given files, files that were never downloaded are missing from the result.<br>
	 */
	@NonNull
	public Map<Key, DownloadStats> files(@NonNull Collection<FileEntity> files) throws SqlException {
		Map<Key, DownloadStats> result = new HashMap<>();
		Map<String, List<String>> byRepository = new HashMap<>();
		files.forEach(file -> byRepository.computeIfAbsent(file.repository(), _ -> new ArrayList<>()).add(file.path()));
		for (Map.Entry<String, List<String>> entry : byRepository.entrySet()) {
			for (List<String> chunk : chunks(List.copyOf(new LinkedHashSet<>(entry.getValue())))) {
				for (DownloadStatsEntity entity : this.database.from(DOWNLOAD_STATS).select()
					.where(SqlCondition.allOf(Sql.equalTo(DOWNLOAD_REPOSITORY, entry.getKey()), Sql.in(DOWNLOAD_PATH, chunk.toArray(String[]::new)))).fetch()) {
					result.put(new Key(entity.repository(), entity.path()), new DownloadStats(entity.count(), entity.lastDownloadedAt()));
				}
			}
		}
		return result;
	}
	
	/**
	 * The statistics of the versions of some packages of one repository, the sums of their files.<br>
	 *
	 * @return The statistics by package name and version, versions that were never downloaded are missing
	 */
	@NonNull
	public Map<String, Map<String, DownloadStats>> versions(@NonNull String repository, @NonNull Collection<String> packages) throws SqlException {
		Map<String, Map<String, DownloadStats>> result = new HashMap<>();
		for (List<String> chunk : chunks(List.copyOf(new LinkedHashSet<>(packages)))) {
			for (var row : this.database.from(FILES).select(FILE_PACKAGE, FILE_VERSION, Sql.sum(DOWNLOAD_COUNT), Sql.max(DOWNLOAD_LAST_AT))
				.innerJoin(DOWNLOAD_STATS, joinCondition())
				.where(SqlCondition.allOf(Sql.equalTo(FILE_REPOSITORY, repository), Sql.in(FILE_PACKAGE, chunk.toArray(String[]::new)), Sql.isNull(FILE_VERSION).not()))
				.groupBy(FILE_PACKAGE, FILE_VERSION).fetch()) {
				result.computeIfAbsent(row.first(), _ -> new HashMap<>()).put(row.second(), new DownloadStats(number(row.third()), row.fourth()));
			}
		}
		return result;
	}
	
	/**
	 * Sums up the statistics of the versions of a package.<br>
	 */
	@NonNull
	public static DownloadStats total(@NonNull Map<String, DownloadStats> versions) {
		return versions.values().stream().reduce(DownloadStats.NONE, DownloadStats::plus);
	}
	
	/**
	 * The statistics of all packages of the given repositories, the sums of their files.<br>
	 *
	 * @return The statistics by repository and package name, packages that were never downloaded are missing
	 */
	@NonNull
	public Map<Key, DownloadStats> packages(@NonNull String @NonNull [] repositories) throws SqlException {
		Map<Key, DownloadStats> result = new HashMap<>();
		if (repositories.length == 0) {
			return result;
		}
		for (var row : this.database.from(FILES).select(FILE_REPOSITORY, FILE_PACKAGE, Sql.sum(DOWNLOAD_COUNT), Sql.max(DOWNLOAD_LAST_AT))
			.innerJoin(DOWNLOAD_STATS, joinCondition())
			.where(SqlCondition.allOf(Sql.in(FILE_REPOSITORY, repositories), Sql.isNull(FILE_PACKAGE).not()))
			.groupBy(FILE_REPOSITORY, FILE_PACKAGE).fetch()) {
			result.put(new Key(row.first(), row.second()), new DownloadStats(number(row.third()), row.fourth()));
		}
		return result;
	}
	
	/**
	 * Deletes the statistics of files that were deleted, run by the maintenance job.<br>
	 * A file uploaded again at the same path keeps the statistics until then, a redeploy replaces the file but not what was downloaded.<br>
	 *
	 * @return The number of deleted rows
	 */
	public int prune() throws SqlException {
		var orphans = this.database.from(DOWNLOAD_STATS).select(DOWNLOAD_REPOSITORY, DOWNLOAD_PATH)
			.leftJoin(FILES, joinCondition())
			.where(Sql.isNull(FILE_PATH)).fetch();
		Map<String, List<String>> byRepository = new HashMap<>();
		orphans.forEach(row -> byRepository.computeIfAbsent(row.first(), _ -> new ArrayList<>()).add(row.second()));
		int deleted = 0;
		for (Map.Entry<String, List<String>> entry : byRepository.entrySet()) {
			for (List<String> chunk : chunks(entry.getValue())) {
				deleted += this.database.from(DOWNLOAD_STATS).delete()
					.where(SqlCondition.allOf(Sql.equalTo(DOWNLOAD_REPOSITORY, entry.getKey()), Sql.in(DOWNLOAD_PATH, chunk.toArray(String[]::new)))).execute();
			}
		}
		return deleted;
	}
	
	/**
	 * Deletes the statistics of a repository, in the transaction that deletes the repository.<br>
	 */
	public void delete(@NonNull SqlProvider sql, @NonNull String repository) throws SqlException {
		sql.from(DOWNLOAD_STATS).delete().where(Sql.equalTo(DOWNLOAD_REPOSITORY, repository)).execute();
	}
	
	/**
	 * Identifies a file (repository and path) or a package (repository and package name).<br>
	 */
	public record Key(@NonNull String repository, @NonNull String name) {}
}
