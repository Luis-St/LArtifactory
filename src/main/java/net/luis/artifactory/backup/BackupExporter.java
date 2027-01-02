package net.luis.artifactory.backup;

import net.luis.artifactory.Application;
import net.luis.artifactory.auth.CredentialCipher;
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
import tools.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.sql.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * Writes an archive of the whole instance or of some repositories from one database snapshot.<br>
 * <p>
 *     The rows are read in one read only transaction with {@code REPEATABLE READ}, which in PostgreSQL reads every table from the snapshot of its first query,
 *     so uploads and deletions continue while the export runs and the archive still holds a consistent state: every file of the archive has its version and its blob.
 *     The transaction only lasts while the rows and the list of blobs are read, the blobs are written afterward.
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
	/**
	 * How long an export holds the deletion of blobs at most, longer than any export is expected to take.<br>
	 */
	private static final Duration HOLD_DEADLINE = Duration.ofDays(2);
	/**
	 * Space an export leaves free on the disk of the backup directory, the same reserve as an upload, so a backup never fills the disk the server writes to.<br>
	 */
	static final long SPACE_RESERVE = 256L * 1024 * 1024;
	/**
	 * The column of each table that holds an encrypted credential.<br>
	 */
	private static final Map<String, String> CREDENTIAL_COLUMNS = Map.of("remote_repositories", "password", "webhooks", "secret");
	private final SqlDatabase database;
	private final BlobStore blobs;
	private final Pepper pepper;
	private final SigningKeys signingKeys;
	private final CredentialCipher credentials;

	BackupExporter(@NonNull SqlDatabase database, @NonNull BlobStore blobs, @NonNull Pepper pepper, @NonNull SigningKeys signingKeys) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.blobs = Objects.requireNonNull(blobs, "Blob store must not be null");
		this.pepper = Objects.requireNonNull(pepper, "Pepper must not be null");
		this.signingKeys = Objects.requireNonNull(signingKeys, "Signing keys must not be null");
		this.credentials = CredentialCipher.of(pepper);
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
		Map<String, List<String>> memberIds = new HashMap<>();
		try (Statement statement = connection.createStatement();
			 ResultSet result = statement.executeQuery("SELECT v.repository, r.name, r.id FROM virtual_members v JOIN repositories r ON r.id = v.member ORDER BY v.repository, v.position")) {
			while (result.next()) {
				members.computeIfAbsent(result.getString(1), _ -> new ArrayList<>()).add(result.getString(2));
				memberIds.computeIfAbsent(result.getString(1), _ -> new ArrayList<>()).add(result.getString(3));
			}
		}
		List<BackupManifest.Archived> repositories = new ArrayList<>();
		try (Statement statement = connection.createStatement();
			 ResultSet result = statement.executeQuery("SELECT r.id, r.name, r.type, k.kind FROM repositories r LEFT JOIN repository_kinds k ON k.repository = r.id ORDER BY r.name, r.type")) {
			while (result.next()) {
				String id = result.getString(1);
				repositories.add(new BackupManifest.Archived(id, result.getString(2), result.getString(3), Objects.requireNonNullElse(result.getString(4), "LOCAL"), members.getOrDefault(id, List.of()),
					memberIds.getOrDefault(id, List.of())));
			}
		}
		return repositories;
	}

	/**
	 * The requested repositories, by their reference or their name.<br>
	 *
	 * @throws IllegalArgumentException If a requested repository does not exist
	 */
	@NonNull
	private static List<BackupManifest.Archived> requested(@NonNull List<BackupManifest.Archived> repositories, @NonNull List<String> requested) {
		for (String reference : requested) {
			if (repositories.stream().noneMatch(repository -> repository.isReferredBy(reference))) {
				throw new IllegalArgumentException("No such repository: " + reference);
			}
		}
		return repositories.stream().filter(repository -> requested.stream().anyMatch(repository::isReferredBy)).toList();
	}

	/**
	 * Writes the archive to the target, encrypted if the request has a passphrase.<br>
	 * <p>
	 *     The rows, the list of blobs, the grants and the open integrity problems are read in the snapshot, which takes little time,
	 *     then the transaction ends and the blobs are written while the {@linkplain BlobStore#hold() hold} keeps them,
	 *     so the snapshot does not stay open for the hours a large archive takes, PostgreSQL could not remove dead rows meanwhile.
	 *     The archive and the rows next to it are only readable by the owner, a full backup carries every secret of the instance.
	 * </p>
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
		createPrivateDirectory(work);
		try (BlobStore.Hold _ = this.blobs.hold("backup export", HOLD_DEADLINE)) {
			progress.phase("tables");
			Instant createdAt = Instant.now();
			BackupOptions options = request.options();
			Map<String, Long> counts = new LinkedHashMap<>();
			Map<String, Path> dumps = new LinkedHashMap<>();
			List<BackupManifest.Archived> repositories;
			List<String> grantSubjects;
			long dataBytes = 0;
			long[] blobStats;
			Path blobList = work.resolve("blobs.list");
			try (SqlTransaction transaction = this.database.beginReadOnlyTransaction(SqlIsolationLevel.REPEATABLE_READ, SqlPropagation.REQUIRES_NEW)) {
				Connection connection = transaction.getConnection();
				repositories = repositories(connection);
				if (!request.full()) {
					repositories = requested(repositories, request.repositories());
				}
				List<String> ids = repositories.stream().map(BackupManifest.Archived::id).toList();
				// A remote repository only carries its cached content with the cache option, its configuration is always carried
				List<String> contentIds = repositories.stream().filter(repository -> options.includeCache() || !"REMOTE".equals(repository.kind())).map(BackupManifest.Archived::id).toList();
				boolean allContent = request.full() && options.includeCache();
				// The upstream passwords of an archive of repositories that is not encrypted are left out, the importing administrator sets them again
				boolean stripPasswords = !request.full() && request.passphrase() == null;
				for (BackupTable table : BackupTable.ALL) {
					if (!table.includedIn(request.full(), options)) {
						continue;
					}
					List<String> filter;
					if (table.repositoryColumn() == null || table.instance()) {
						filter = null;
					} else if (table.content()) {
						filter = allContent ? null : contentIds;
					} else {
						filter = request.full() ? null : ids;
					}
					Path dump = work.resolve(table.name() + ".jsonl");
					counts.put(table.name(), this.dump(connection, table, filter, dump, stripPasswords && "remote_repositories".equals(table.name()) ? warnings : null));
					dumps.put(table.name(), dump);
					dataBytes += Files.size(dump);
					if (cancelled.getAsBoolean()) {
						throw new InterruptedException("The export was cancelled");
					}
				}
				grantSubjects = BackupTable.ACCESS_GRANTS.includedIn(request.full(), options) ? grantSubjects(connection, request.full() ? null : ids) : List.of();
				List<String> blobFilter = allContent ? null : contentIds;
				blobStats = this.blobStats(connection, blobFilter);
				this.listBlobs(connection, blobFilter, blobList);
				this.warnIntegrityProblems(connection, blobFilter, warnings);
			}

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
				if (request.passphrase() == null) {
					warnings.add("The full backup is not encrypted, it carries the password pepper, the signing keys and the upstream passwords, protect it like the server itself");
				}
			}
			BackupManifest manifest = new BackupManifest(BackupManifest.FORMAT, Application.VERSION, schemaVersion(), createdAt, actor, request.full() ? BackupManifest.FULL : BackupManifest.REPOSITORIES,
				repositories, options, counts, blobStats[0], blobStats[1], List.copyOf(secrets.keySet()), grantSubjects);
			// The rows are already written next to the archive, the archive needs their size once more and the size of the blobs
			requireSpace(blobStats[1] + dataBytes, Files.getFileStore(work).getUsableSpace());
			progress.total(blobStats[1] + dataBytes);

			long modified = createdAt.getEpochSecond();
			try (OutputStream file = new BufferedOutputStream(createPrivateFile(target), 1024 * 1024);
				 OutputStream output = request.passphrase() == null ? file : BackupCipher.encrypt(file, request.passphrase());
				 TarWriter tar = new TarWriter(output)) {
				tar.file(BackupManifest.ENTRY, Json.MAPPER.writerWithDefaultPrettyPrinter().writeValueAsBytes(manifest), modified);
				for (Map.Entry<String, byte[]> secret : secrets.entrySet()) {
					tar.file("secrets/" + secret.getKey(), secret.getValue(), modified);
				}
				progress.phase("blobs");
				this.writeBlobs(blobList, tar, modified, progress, warnings, cancelled);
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
	 * Refuses an export that does not fit on the disk of the backup directory, it would fail after hours of writing and leave the disk full meanwhile.<br>
	 *
	 * @param needed The bytes the archive needs
	 * @param usable The free bytes of the disk
	 * @throws IOException If the archive and the reserve do not fit
	 */
	static void requireSpace(long needed, long usable) throws IOException {
		if (needed > usable - SPACE_RESERVE) {
			throw new IOException("The archive needs about " + needed + " bytes, the disk of the backup directory has " + Math.max(0, usable - SPACE_RESERVE)
				+ " bytes available, free space or move ARTIFACTORY_BACKUP_PATH to a larger disk");
		}
	}

	/**
	 * The size of the blobs an export would write, so the space it needs is known before it is started.<br>
	 *
	 * @return The number and the size of the blobs
	 * @throws IllegalArgumentException If a requested repository does not exist
	 */
	long @NonNull [] estimate(@NonNull ExportRequest request) throws Exception {
		try (SqlTransaction transaction = this.database.beginReadOnlyTransaction(SqlIsolationLevel.REPEATABLE_READ, SqlPropagation.REQUIRES_NEW)) {
			Connection connection = transaction.getConnection();
			List<BackupManifest.Archived> repositories = repositories(connection);
			if (!request.full()) {
				repositories = requested(repositories, request.repositories());
			}
			boolean cache = request.options().includeCache();
			List<String> contentIds = repositories.stream().filter(repository -> cache || !"REMOTE".equals(repository.kind())).map(BackupManifest.Archived::id).toList();
			return this.blobStats(connection, request.full() && cache ? null : contentIds);
		}
	}

	/**
	 * Creates a file that only its owner can read and write, on file systems with posix permissions, it must not exist yet.<br>
	 */
	@NonNull
	static OutputStream createPrivateFile(@NonNull Path file) throws IOException {
		if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
			Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
			return Files.newOutputStream(file, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
		}
		return Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
	}

	/**
	 * Creates a directory that only its owner can read, on file systems with posix permissions, and its missing parents.<br>
	 */
	static void createPrivateDirectory(@NonNull Path directory) throws IOException {
		if (Files.exists(directory)) {
			return;
		}
		if (directory.getParent() != null) {
			Files.createDirectories(directory.getParent());
		}
		if (directory.getFileSystem().supportedFileAttributeViews().contains("posix")) {
			Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
		} else {
			Files.createDirectory(directory);
		}
	}

	/**
	 * The readable form of the repository with the id.<br>
	 */
	@NonNull
	private static String reference(@NonNull Connection connection, @NonNull String id) throws SQLException {
		try (PreparedStatement statement = connection.prepareStatement("SELECT type || '/' || name FROM repositories WHERE id = ?")) {
			statement.setString(1, id);
			try (ResultSet result = statement.executeQuery()) {
				return result.next() ? result.getString(1) : id;
			}
		}
	}

	/**
	 * Writes the rows of a table to a file, one json object per line.<br>
	 *
	 * @param repositories The ids of the repositories whose rows are written, null for all rows
	 * @param stripPasswords Receives a warning for every password that is left out, null to write the passwords
	 * @return The number of rows
	 */
	private long dump(@NonNull Connection connection, @NonNull BackupTable table, @Nullable List<String> repositories, @NonNull Path file, @Nullable Warnings stripPasswords) throws SQLException, IOException {
		String sql = "SELECT * FROM " + BackupRows.quote(table.name());
		if (repositories != null) {
			sql += " WHERE " + BackupRows.quote(Objects.requireNonNull(table.repositoryColumn())) + " = ANY(?)";
		}
		long count = 0;
		try (PreparedStatement statement = connection.prepareStatement(sql);
			 Writer writer = new BufferedWriter(new OutputStreamWriter(createPrivateFile(file), StandardCharsets.UTF_8))) {
			statement.setFetchSize(FETCH_SIZE);
			if (repositories != null) {
				statement.setArray(1, connection.createArrayOf("varchar", repositories.toArray()));
			}
			try (ResultSet result = statement.executeQuery()) {
				while (result.next()) {
					ObjectNode row = BackupRows.read(result);
					// The credentials are encrypted with the pepper of this server, the archive carries them decrypted, so an import on another server can encrypt them with its own
					String secretColumn = CREDENTIAL_COLUMNS.get(table.name());
					if (secretColumn != null && row.hasNonNull(secretColumn)) {
						row.put(secretColumn, this.credentials.open(row.get(secretColumn).asString()));
					}
					if (stripPasswords != null && row.hasNonNull("password")) {
						row.putNull("password");
						stripPasswords.add("The upstream password of the remote repository " + reference(connection, row.path("repository").asString("")) + " was left out of the archive, it is not encrypted, "
							+ "set the password again after the import");
					}
					writer.write(Json.MAPPER.writeValueAsString(row));
					writer.write('\n');
					count++;
				}
			}
		}
		return count;
	}

	/**
	 * The users and groups the grants of the repositories name, as {@code user:<name>} and {@code group:<name>}, so an import can ask which of them to grant.<br>
	 *
	 * @param repositories The repositories, null for all
	 */
	@NonNull
	private static List<String> grantSubjects(@NonNull Connection connection, @Nullable List<String> repositories) throws SQLException {
		String sql = "SELECT DISTINCT subject_type, subject FROM access_grants" + (repositories == null ? "" : " WHERE repository = ANY(?)") + " ORDER BY subject_type, subject";
		List<String> subjects = new ArrayList<>();
		try (PreparedStatement statement = connection.prepareStatement(sql)) {
			if (repositories != null) {
				statement.setArray(1, connection.createArrayOf("varchar", repositories.toArray()));
			}
			try (ResultSet result = statement.executeQuery()) {
				while (result.next()) {
					subjects.add(result.getString(1) + ":" + result.getString(2));
				}
			}
		}
		return subjects;
	}

	/**
	 * Warns about the files of the archive the integrity check found missing or damaged, their content is exported as it is stored,
	 * an import skips a damaged blob, so the damage would otherwise only show in the restored instance.<br>
	 */
	private void warnIntegrityProblems(@NonNull Connection connection, @Nullable List<String> repositories, @NonNull Warnings warnings) throws SQLException {
		String sql = "SELECT coalesce(r.type || '/' || r.name, p.repository), p.path, p.kind FROM integrity_problems p LEFT JOIN repositories r ON r.id = p.repository" + (repositories == null ? "" : " WHERE p.repository = ANY(?)")
			+ " ORDER BY 1, p.path";
		try (PreparedStatement statement = connection.prepareStatement(sql)) {
			if (repositories != null) {
				statement.setArray(1, connection.createArrayOf("varchar", repositories.toArray()));
			}
			try (ResultSet result = statement.executeQuery()) {
				while (result.next()) {
					warnings.add("The integrity check reports the file " + result.getString(2) + " of " + result.getString(1) + " as " + result.getString(3).toLowerCase(Locale.ROOT)
						+ ", the archive carries it as stored and an import skips damaged content, repair it first");
				}
			}
		}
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

	/**
	 * Writes the distinct blobs of the snapshot to a file, one {@code <sha256> <size>} per line, so they are written after the snapshot ended.<br>
	 */
	private void listBlobs(@NonNull Connection connection, @Nullable List<String> repositories, @NonNull Path file) throws SQLException, IOException {
		try (PreparedStatement statement = connection.prepareStatement(blobQuery(repositories) + " ORDER BY sha256");
			 Writer writer = new BufferedWriter(new OutputStreamWriter(createPrivateFile(file), StandardCharsets.US_ASCII))) {
			statement.setFetchSize(FETCH_SIZE);
			if (repositories != null) {
				statement.setArray(1, connection.createArrayOf("varchar", repositories.toArray()));
			}
			try (ResultSet result = statement.executeQuery()) {
				while (result.next()) {
					writer.write(result.getString(1) + " " + result.getLong(2) + "\n");
				}
			}
		}
	}

	private void writeBlobs(@NonNull Path list, @NonNull TarWriter tar, long modified, @NonNull Progress progress, @NonNull Warnings warnings, @NonNull BooleanSupplier cancelled) throws Exception {
		try (BufferedReader reader = Files.newBufferedReader(list, StandardCharsets.US_ASCII)) {
			String line;
			while ((line = reader.readLine()) != null) {
				if (cancelled.getAsBoolean()) {
					throw new InterruptedException("The export was cancelled");
				}
				int space = line.indexOf(' ');
				String sha256 = line.substring(0, space);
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
					progress.add(Long.parseLong(line.substring(space + 1)));
					continue;
				}
				progress.add(size);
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
