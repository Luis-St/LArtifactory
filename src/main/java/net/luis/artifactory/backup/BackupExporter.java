package net.luis.artifactory.backup;

import net.luis.artifactory.Application;
import net.luis.artifactory.auth.Pepper;
import net.luis.artifactory.database.Migrations;
import net.luis.artifactory.repository.SigningKey;
import net.luis.artifactory.repository.SigningKeys;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.TarWriter;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.transaction.SqlIsolationLevel;
import net.luis.utils.io.database.transaction.SqlPropagation;
import net.luis.utils.io.database.transaction.SqlTransaction;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * Writes an archive of the whole instance or of some repositories from one database snapshot.<br>
 * <p>
 *     The rows are read in one read only transaction with {@code REPEATABLE READ}, which in PostgreSQL reads every table from the snapshot of its first query,
 *     so uploads and deletions continue while the export runs and the archive still holds a consistent state: every file of the archive has its version and its blob.
 *     Blobs are content addressed and never change, so reading them later than the rows reads the content the rows name.
 *     A file deleted after the snapshot would release its blob though, so the export {@linkplain BlobStore#hold() holds} the deletion of blobs until it is written.
 * </p>
 * <p>
 *     The archive is a tar file: {@code manifest.json} first, then the secrets of a full backup below {@code secrets/}, then every blob once below {@code blobs/{sha256}},
 *     then the rows of each table as json lines below {@code data/{table}.jsonl}.
 *     The rows are written to files next to the archive first, a tar entry needs its size before its content,
 *     and the manifest with the number of rows comes first so an import can check the archive before it reads the rest.
 * </p>
 */
final class BackupExporter {

	private static final int FETCH_SIZE = 1000;
	private final SqlDatabase database;
	private final BlobStore blobs;
	private final Pepper pepper;
	private final SigningKeys signingKeys;

	BackupExporter(@NonNull SqlDatabase database, @NonNull BlobStore blobs, @NonNull Pepper pepper, @NonNull SigningKeys signingKeys) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.blobs = Objects.requireNonNull(blobs, "Blob store must not be null");
		this.pepper = Objects.requireNonNull(pepper, "Pepper must not be null");
		this.signingKeys = Objects.requireNonNull(signingKeys, "Signing keys must not be null");
	}

	/**
	 * The version of the last migration, the schema the rows of a new archive have.<br>
	 */
	@NonNull
	static String schemaVersion() {
		return Migrations.ALL.getLast().version().toString(false, false);
	}

	/**
	 * The repositories of the snapshot with their class and members.<br>
	 */
	@NonNull
	static List<BackupManifest.Archived> repositories(@NonNull Connection connection) throws SQLException {
		Map<String, List<String>> members = new HashMap<>();
		try (Statement statement = connection.createStatement(); ResultSet result = statement.executeQuery("SELECT repository, member FROM virtual_members ORDER BY repository, position")) {
			while (result.next()) {
				members.computeIfAbsent(result.getString(1), _ -> new ArrayList<>()).add(result.getString(2));
			}
		}
		List<BackupManifest.Archived> repositories = new ArrayList<>();
		try (Statement statement = connection.createStatement();
			 ResultSet result = statement.executeQuery("SELECT r.name, r.type, k.kind FROM repositories r LEFT JOIN repository_kinds k ON k.repository = r.name ORDER BY r.name")) {
			while (result.next()) {
				String name = result.getString(1);
				repositories.add(new BackupManifest.Archived(name, result.getString(2), Objects.requireNonNullElse(result.getString(3), "LOCAL"), members.getOrDefault(name, List.of())));
			}
		}
		return repositories;
	}

	/**
	 * Writes the archive to the target, encrypted if the request has a passphrase.<br>
	 *
	 * @param work A directory for the rows of the tables, it is deleted afterward
	 * @param warnings Receives what the export skipped
	 * @param cancelled Whether the export should stop, e.g. because the server stops
	 * @return The manifest of the archive
	 * @throws IllegalArgumentException If a requested repository does not exist
	 */
	@NonNull
	BackupManifest export(@NonNull ExportRequest request, @Nullable String actor, @NonNull Path target, @NonNull Path work, @NonNull Progress progress, @NonNull Warnings warnings,
						  @NonNull BooleanSupplier cancelled) throws Exception {
		Files.createDirectories(work);
		try (BlobStore.Hold _ = this.blobs.hold();
			 SqlTransaction transaction = this.database.beginReadOnlyTransaction(SqlIsolationLevel.REPEATABLE_READ, SqlPropagation.REQUIRES_NEW)) {
			Connection connection = transaction.getConnection();
			progress.phase("tables");
			Instant createdAt = Instant.now();
			List<BackupManifest.Archived> repositories = repositories(connection);
			if (!request.full()) {
				Set<String> requested = new LinkedHashSet<>(request.repositories());
				for (String name : requested) {
					if (repositories.stream().noneMatch(repository -> repository.name().equals(name))) {
						throw new IllegalArgumentException("No such repository: " + name);
					}
				}
				repositories = repositories.stream().filter(repository -> requested.contains(repository.name())).toList();
			}
			BackupOptions options = request.options();
			List<String> names = repositories.stream().map(BackupManifest.Archived::name).toList();
			// A remote repository only carries its cached content with the cache option, its configuration is always carried
			List<String> contentNames = repositories.stream().filter(repository -> options.includeCache() || !"REMOTE".equals(repository.kind())).map(BackupManifest.Archived::name).toList();
			boolean allContent = request.full() && options.includeCache();

			Map<String, Long> counts = new LinkedHashMap<>();
			Map<String, Path> dumps = new LinkedHashMap<>();
			long dataBytes = 0;
			for (BackupTable table : BackupTable.ALL) {
				if (!table.includedIn(request.full(), options)) {
					continue;
				}
				List<String> filter;
				if (table.repositoryColumn() == null || table.instance()) {
					filter = null;
				} else if (table.content()) {
					filter = allContent ? null : contentNames;
				} else {
					filter = request.full() ? null : names;
				}
				Path dump = work.resolve(table.name() + ".jsonl");
				counts.put(table.name(), this.dump(connection, table, filter, dump));
				dumps.put(table.name(), dump);
				dataBytes += Files.size(dump);
				if (cancelled.getAsBoolean()) {
					throw new InterruptedException("The export was cancelled");
				}
			}

			List<String> blobFilter = allContent ? null : contentNames;
			long[] blobStats = this.blobStats(connection, blobFilter);
			Map<String, byte[]> secrets = new LinkedHashMap<>();
			if (request.full()) {
				secrets.put("pepper", (Base64.getEncoder().encodeToString(this.pepper.secret()) + "\n").getBytes(StandardCharsets.US_ASCII));
				for (SigningKey.Purpose purpose : SigningKeys.PURPOSES) {
					Path file = this.signingKeys.generatedFile(purpose);
					if (file != null) {
						secrets.put(purpose.fileName(), Files.readAllBytes(file));
					} else if (this.signingKeys.isConfigured(purpose)) {
						warnings.add("The " + purpose.label() + " signing key is configured with " + purpose.keyVariable() + " and not part of the backup, configure it on the restored server as well");
					}
				}
			}
			BackupManifest manifest = new BackupManifest(BackupManifest.FORMAT, Application.VERSION, schemaVersion(), createdAt, actor, request.full() ? BackupManifest.FULL : BackupManifest.REPOSITORIES,
				repositories, options, counts, blobStats[0], blobStats[1], List.copyOf(secrets.keySet()));
			progress.total(blobStats[1] + dataBytes);

			long modified = createdAt.getEpochSecond();
			try (OutputStream file = new BufferedOutputStream(Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), 1024 * 1024);
				 OutputStream output = request.passphrase() == null ? file : BackupCipher.encrypt(file, request.passphrase());
				 TarWriter tar = new TarWriter(output)) {
				tar.file(BackupManifest.ENTRY, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest), modified);
				for (Map.Entry<String, byte[]> secret : secrets.entrySet()) {
					tar.file("secrets/" + secret.getKey(), secret.getValue(), modified);
				}
				progress.phase("blobs");
				this.writeBlobs(connection, blobFilter, tar, modified, progress, warnings, cancelled);
				progress.phase("data");
				for (Map.Entry<String, Path> dump : dumps.entrySet()) {
					long size = Files.size(dump.getValue());
					try (InputStream input = Files.newInputStream(dump.getValue())) {
						tar.file("data/" + dump.getKey() + ".jsonl", size, modified, input);
					}
					progress.add(size);
				}
			}
			return manifest;
		} finally {
			deleteDirectory(work);
		}
	}

	/**
	 * Writes the rows of a table to a file, one json object per line.<br>
	 *
	 * @param repositories The repositories whose rows are written, null for all rows
	 * @return The number of rows
	 */
	private long dump(@NonNull Connection connection, @NonNull BackupTable table, @Nullable List<String> repositories, @NonNull Path file) throws SQLException, IOException {
		String sql = "SELECT * FROM " + BackupRows.quote(table.name());
		if (repositories != null) {
			sql += " WHERE " + BackupRows.quote(Objects.requireNonNull(table.repositoryColumn())) + " = ANY(?)";
		}
		long count = 0;
		try (PreparedStatement statement = connection.prepareStatement(sql);
			 Writer writer = new BufferedWriter(new OutputStreamWriter(Files.newOutputStream(file), StandardCharsets.UTF_8))) {
			statement.setFetchSize(FETCH_SIZE);
			if (repositories != null) {
				statement.setArray(1, connection.createArrayOf("varchar", repositories.toArray()));
			}
			try (ResultSet result = statement.executeQuery()) {
				while (result.next()) {
					writer.write(Json.MAPPER.writeValueAsString(BackupRows.read(result)));
					writer.write('\n');
					count++;
				}
			}
		}
		return count;
	}

	@NonNull
	private static String blobQuery(@Nullable List<String> repositories) {
		return "SELECT sha256, max(size) AS size FROM files" + (repositories == null ? "" : " WHERE repository = ANY(?)") + " GROUP BY sha256";
	}

	/**
	 * The number and the size of the distinct blobs the files of the repositories reference.<br>
	 */
	private long @NonNull [] blobStats(@NonNull Connection connection, @Nullable List<String> repositories) throws SQLException {
		try (PreparedStatement statement = connection.prepareStatement("SELECT count(*), coalesce(sum(b.size), 0) FROM (" + blobQuery(repositories) + ") b")) {
			if (repositories != null) {
				statement.setArray(1, connection.createArrayOf("varchar", repositories.toArray()));
			}
			try (ResultSet result = statement.executeQuery()) {
				result.next();
				return new long[] { result.getLong(1), result.getLong(2) };
			}
		}
	}

	private void writeBlobs(@NonNull Connection connection, @Nullable List<String> repositories, @NonNull TarWriter tar, long modified, @NonNull Progress progress, @NonNull Warnings warnings,
							@NonNull BooleanSupplier cancelled) throws Exception {
		try (PreparedStatement statement = connection.prepareStatement(blobQuery(repositories) + " ORDER BY sha256")) {
			statement.setFetchSize(FETCH_SIZE);
			if (repositories != null) {
				statement.setArray(1, connection.createArrayOf("varchar", repositories.toArray()));
			}
			try (ResultSet result = statement.executeQuery()) {
				while (result.next()) {
					if (cancelled.getAsBoolean()) {
						throw new InterruptedException("The export was cancelled");
					}
					String sha256 = result.getString(1);
					long size;
					try {
						// The size of a tar entry precedes its content, a blob of a remote storage location is downloaded to a local file first
						size = this.blobs.withLocalFile(sha256, path -> {
							long length = Files.size(path);
							try (InputStream input = Files.newInputStream(path)) {
								tar.file("blobs/" + sha256, length, modified, input);
							}
							return length;
						});
					} catch (NoSuchFileException e) {
						warnings.add("The blob " + sha256 + " is missing from the storage, its files are exported without content");
						progress.add(result.getLong(2));
						continue;
					}
					progress.add(size);
				}
			}
		}
	}

	static void deleteDirectory(@NonNull Path directory) throws IOException {
		if (!Files.exists(directory)) {
			return;
		}
		try (var paths = Files.walk(directory)) {
			for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(path);
			}
		}
	}
}
