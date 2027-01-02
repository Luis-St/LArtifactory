package net.luis.artifactory.backup;

import net.luis.artifactory.auth.AuthService;
import net.luis.artifactory.auth.Pepper;
import net.luis.artifactory.config.EnvKeys;
import net.luis.artifactory.config.ServerConfig;
import net.luis.artifactory.database.Tables;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.repository.*;
import net.luis.artifactory.settings.SettingsService;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.storage.StorageService;
import net.luis.artifactory.storage.StoredBlob;
import net.luis.artifactory.util.Json;
import net.luis.artifactory.util.TarReader;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.exception.SqlException;
import net.luis.utils.io.database.transaction.SqlTransaction;
import net.luis.utils.util.Version;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Restores the instance from a full backup or imports repositories from any archive.<br>
 * <p>
 *     The archive is read once as a stream: the manifest is checked first, the secrets are kept in memory, every blob is verified against its sha256 and stored,
 *     and the rows of all tables are written in one transaction, so a failed import changes no row. A blob that is already stored is only verified, not written again.
 *     The deletion of blobs is {@linkplain BlobStore#hold() held} until the rows are committed, the blobs of skipped repositories are removed later by the maintenance job.
 * </p>
 * <p>
 *     Rows are matched to the columns of the current schema by name: a column the archive does not have gets its default, which is how the rows of an older schema
 *     are imported, and an archive of a newer schema is refused because its rows may need columns this server does not know.
 * </p>
 */
final class BackupImporter {

	private static final Logger LOGGER = LoggerFactory.getLogger(BackupImporter.class);
	private static final Pattern BLOB_ENTRY = Pattern.compile("blobs/([a-f0-9]{64})");
	private static final Pattern DATA_ENTRY = Pattern.compile("data/([a-z_]+)\\.jsonl");
	private static final int MAX_MANIFEST = 16 * 1024 * 1024;
	private static final int MAX_SECRET = 1024 * 1024;
	private static final int BATCH = 500;
	/**
	 * How long an import holds the deletion of blobs at most, longer than any import is expected to take.<br>
	 */
	private static final java.time.Duration HOLD_DEADLINE = java.time.Duration.ofDays(2);
	private final ServerConfig config;
	private final SqlDatabase database;
	private final ArtifactService artifacts;
	private final RepositoryService repositories;
	private final Pepper pepper;
	private final SigningKeys signingKeys;
	private final SettingsService settings;
	private final AuthService auth;
	private final StorageService storage;
	private final WebhookService webhooks;

	BackupImporter(@NonNull ServerConfig config, @NonNull SqlDatabase database, @NonNull ArtifactService artifacts, @NonNull RepositoryService repositories, @NonNull Pepper pepper, @NonNull SigningKeys signingKeys,
				   @NonNull SettingsService settings, @NonNull AuthService auth, @NonNull StorageService storage, @NonNull WebhookService webhooks) {
		this.storage = Objects.requireNonNull(storage, "Storage service must not be null");
		this.webhooks = Objects.requireNonNull(webhooks, "Webhook service must not be null");
		this.config = Objects.requireNonNull(config, "Config must not be null");
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.artifacts = Objects.requireNonNull(artifacts, "Artifact service must not be null");
		this.repositories = Objects.requireNonNull(repositories, "Repository service must not be null");
		this.pepper = Objects.requireNonNull(pepper, "Pepper must not be null");
		this.signingKeys = Objects.requireNonNull(signingKeys, "Signing keys must not be null");
		this.settings = Objects.requireNonNull(settings, "Settings must not be null");
		this.auth = Objects.requireNonNull(auth, "Auth service must not be null");
	}

	/**
	 * Opens an archive for reading, decrypted with the passphrase if it is encrypted.<br>
	 *
	 * @param counted Receives the number of bytes read from the file, e.g. for the progress
	 * @throws IllegalArgumentException If the archive is encrypted and no passphrase is given
	 * @throws BackupCipher.WrongPassphraseException If the passphrase is wrong
	 */
	@NonNull
	static InputStream open(@NonNull Path archive, @Nullable String passphrase, @Nullable Progress counted) throws IOException {
		boolean encrypted = BackupCipher.isEncrypted(archive.toFile());
		if (encrypted && (passphrase == null || passphrase.isEmpty())) {
			throw new IllegalArgumentException("The archive is encrypted, the passphrase is required");
		}
		InputStream file = new BufferedInputStream(Files.newInputStream(archive), 1024 * 1024);
		if (counted != null) {
			file = new FilterInputStream(file) {
				@Override
				public int read() throws IOException {
					int value = super.read();
					if (value >= 0) {
						counted.add(1);
					}
					return value;
				}

				@Override
				public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
					int read = super.read(buffer, offset, length);
					if (read > 0) {
						counted.add(read);
					}
					return read;
				}
			};
		}
		try {
			return encrypted ? BackupCipher.decrypt(file, Objects.requireNonNull(passphrase)) : file;
		} catch (IOException | RuntimeException e) {
			file.close();
			throw e;
		}
	}

	/**
	 * Reads the manifest, the first entry of the archive.<br>
	 *
	 * @throws IOException If the archive has no manifest
	 */
	@NonNull
	static BackupManifest readManifest(@NonNull TarReader tar) throws IOException {
		TarReader.Entry entry = tar.next();
		if (entry == null || !BackupManifest.ENTRY.equals(entry.name())) {
			throw new IOException("The file is no backup archive, it does not start with " + BackupManifest.ENTRY);
		}
		byte[] content = tar.read(MAX_MANIFEST);
		if (content == null) {
			throw new IOException("The manifest of the archive is too large");
		}
		try {
			return Json.MAPPER.readValue(content, BackupManifest.class);
		} catch (JacksonException e) {
			throw new IOException("The manifest of the archive is invalid: " + e.getOriginalMessage(), e);
		}
	}

	@NonNull
	static BackupManifest readManifest(@NonNull Path archive, @Nullable String passphrase) throws IOException {
		try (TarReader tar = new TarReader(open(archive, passphrase, null))) {
			return readManifest(tar);
		}
	}

	/**
	 * Refuses an archive this server can not read: a newer format or the rows of a newer schema.<br>
	 *
	 * @throws IllegalArgumentException If the archive can not be imported
	 */
	static void check(@NonNull BackupManifest manifest) {
		if (manifest.format() < 1 || manifest.format() > BackupManifest.FORMAT) {
			throw new IllegalArgumentException("The archive has the format " + manifest.format() + " of a newer server (" + manifest.serverVersion() + "), this server reads up to format " + BackupManifest.FORMAT
				+ ", update the server first");
		}
		Version schema;
		try {
			schema = Version.parse(manifest.schemaVersion());
		} catch (RuntimeException e) {
			throw new IllegalArgumentException("The archive has the invalid schema version " + manifest.schemaVersion());
		}
		Version current = Version.parse(BackupExporter.schemaVersion());
		if (schema.compareTo(current) > 0) {
			throw new IllegalArgumentException("The archive has the database schema " + manifest.schemaVersion() + " of a newer server (" + manifest.serverVersion() + "), this server has " + current.toString(false, false)
				+ ", update the server first");
		}
	}

	@NonNull
	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Missing digest algorithm SHA-256", e);
		}
	}

	/**
	 * Imports the archive.<br>
	 *
	 * @param actor The administrator that started the import
	 * @throws IllegalArgumentException If the archive or the request can not be imported, nothing was changed then
	 */
	@NonNull
	Result run(@NonNull Path archive, @NonNull ImportRequest request, @NonNull String actor, @NonNull Progress progress, @NonNull Warnings warnings, @NonNull BooleanSupplier cancelled) throws Exception {
		boolean full = BackupManifest.FULL.equals(request.mode());
		progress.total(Files.size(archive));
		progress.phase("blobs");
		try (TarReader tar = new TarReader(open(archive, request.passphrase(), progress)); BlobStore.Hold _ = this.artifacts.blobStore().hold("backup import", HOLD_DEADLINE)) {
			BackupManifest manifest = readManifest(tar);
			check(manifest);
			Plan plan = full ? this.planRestore(manifest, request, actor) : this.planImport(manifest, request, warnings);
			Set<String> damaged = this.damagedBlobs();
			Map<String, byte[]> secrets = new HashMap<>();
			long stored = 0;
			long present = 0;
			TarReader.Entry entry;
			while ((entry = tar.next()) != null) {
				if (cancelled.getAsBoolean()) {
					throw new InterruptedException("The import was cancelled");
				}
				if (!entry.isFile()) {
					continue;
				}
				if (entry.name().startsWith("secrets/")) {
					byte[] secret = tar.read(MAX_SECRET);
					if (secret == null) {
						throw new IOException("The secret " + entry.name() + " of the archive is too large");
					}
					secrets.put(entry.name().substring("secrets/".length()), secret);
					if (full && "secrets/pepper".equals(entry.name())) {
						this.checkPepper(secret);
					}
					continue;
				}
				var blob = BLOB_ENTRY.matcher(entry.name());
				if (blob.matches()) {
					switch (this.storeBlob(blob.group(1), tar.content(), damaged.contains(blob.group(1)), warnings)) {
						case STORED -> stored++;
						case PRESENT -> present++;
						case SKIPPED -> {}
					}
					continue;
				}
				if (DATA_ENTRY.matcher(entry.name()).matches()) {
					progress.phase("data");
					Map<String, Long> rows = this.importRows(tar, entry, manifest, plan, request, warnings);
					return this.finish(manifest, plan, request, secrets, rows, stored, present, warnings);
				}
				warnings.add("The archive has the unknown entry " + entry.name() + ", it was skipped");
			}
			// An archive without rows, e.g. of repositories that hold nothing, still has the rows of its repositories, so this is a truncated archive
			throw new IOException("The archive ends before its data, it is incomplete");
		}
	}

	/**
	 * Refuses a full restore whose pepper differs from a pepper configured in the environment, the restored password hashes could never be verified.<br>
	 */
	private void checkPepper(byte @NonNull [] content) {
		byte[] secret = Base64.getDecoder().decode(new String(content, StandardCharsets.US_ASCII).strip());
		if (!this.pepper.matches(secret) && this.config.passwordPepper() != null) {
			throw new IllegalArgumentException("The backup has another password pepper than " + EnvKeys.PASSWORD_PEPPER + " of this server, its passwords, recovery codes and two-factor secrets would not verify. "
				+ "Set " + EnvKeys.PASSWORD_PEPPER + " to 'base64:' followed by the content of secrets/pepper of the archive, or remove it so the restore replaces the generated pepper");
		}
	}

	/**
	 * The blobs the integrity check found missing or damaged, an import replaces them with the verified copy of the archive.<br>
	 */
	@NonNull
	private Set<String> damagedBlobs() throws SqlException {
		Set<String> damaged = new HashSet<>();
		for (var problem : this.database.from(Tables.INTEGRITY_PROBLEMS).select().fetch()) {
			damaged.add(problem.sha256());
		}
		return damaged;
	}

	/**
	 * Stores a blob of the archive, or only verifies it if it is already stored.<br>
	 * A stored blob the integrity check reports as damaged is replaced with the copy of the archive if that copy matches its digest.<br>
	 *
	 * @param damaged Whether the integrity check has an open problem for the blob
	 * @return Whether the blob was stored, was already stored or was skipped because it is damaged
	 */
	@NonNull
	private BlobResult storeBlob(@NonNull String sha256, @NonNull InputStream content, boolean damaged, @NonNull Warnings warnings) throws IOException {
		BlobStore blobs = this.artifacts.blobStore();
		if (damaged && blobs.exists(sha256)) {
			if (blobs.restoreVerified(content, sha256) == null) {
				warnings.add("The blob " + sha256 + " is damaged both on this server and in the archive, it was kept as it is");
				return BlobResult.PRESENT;
			}
			warnings.add("The blob " + sha256 + " the integrity check reports as damaged was replaced with the verified copy of the archive, run the integrity check again");
			return BlobResult.STORED;
		}
		if (blobs.exists(sha256)) {
			MessageDigest digest = sha256();
			byte[] buffer = new byte[64 * 1024];
			int read;
			while ((read = content.read(buffer)) != -1) {
				digest.update(buffer, 0, read);
			}
			if (!HexFormat.of().formatHex(digest.digest()).equals(sha256)) {
				warnings.add("The blob " + sha256 + " of the archive is damaged, the stored copy of this server is used");
			}
			return BlobResult.PRESENT;
		}
		StoredBlob blob = blobs.storeVerified(content, sha256);
		if (blob == null) {
			warnings.add("The blob " + sha256 + " of the archive is damaged and was skipped, its files are not imported");
			return BlobResult.SKIPPED;
		}
		return BlobResult.STORED;
	}

	/**
	 * Plans a full restore: the archive has to be a full backup, and an instance that holds more than its initial administrator needs the confirmation.<br>
	 */
	@NonNull
	private Plan planRestore(@NonNull BackupManifest manifest, @NonNull ImportRequest request, @NonNull String actor) throws SqlException {
		if (!manifest.full()) {
			throw new IllegalArgumentException("Only a full backup restores the instance, import the repositories of this archive instead");
		}
		List<RepositoryEntity> existing = this.repositories.list();
		if (!request.confirm()) {
			long users = this.database.from(Tables.USERS).select().fetch().stream().filter(user -> !user.username().equals(actor)).count();
			if (!existing.isEmpty() || users > 0) {
				throw new IllegalArgumentException("The instance is not empty (" + existing.size() + " repositories, " + users + " further users), a full restore replaces everything, "
					+ "confirm it to replace the instance");
			}
		}
		Map<String, Target> targets = new LinkedHashMap<>();
		List<ImportReport.Outcome> outcomes = new ArrayList<>();
		for (BackupManifest.Archived repository : manifest.repositories()) {
			// The repositories of an archive without ids get new ones, the rows that refer to their names are changed to them
			targets.put(repository.key(), new Target(Objects.requireNonNullElseGet(repository.id(), BackupImporter::newId), repository.type(), repository.name()));
			outcomes.add(new ImportReport.Outcome(repository.reference(), repository.reference(), ImportReport.CREATED, null));
		}
		return new Plan(true, targets, Map.of(), outcomes, List.of(), existing.stream().map(RepositoryEntity::id).toList());
	}

	@NonNull
	private static String newId() {
		return UUID.randomUUID().toString();
	}

	/**
	 * Plans an import of repositories: which repositories of the archive are imported under which name, and which existing ones they replace.<br>
	 */
	@NonNull
	private Plan planImport(@NonNull BackupManifest manifest, @NonNull ImportRequest request, @NonNull Warnings warnings) throws SqlException {
		for (String reference : request.repositories()) {
			if (manifest.repositories().stream().noneMatch(repository -> repository.isReferredBy(reference))) {
				throw new IllegalArgumentException("The archive has no repository " + reference);
			}
		}
		List<BackupManifest.Archived> selected = request.repositories().isEmpty() ? manifest.repositories()
			: manifest.repositories().stream().filter(repository -> request.repositories().stream().anyMatch(repository::isReferredBy)).toList();
		if (selected.isEmpty()) {
			throw new IllegalArgumentException("The archive has no repositories");
		}
		Map<String, Target> targets = new LinkedHashMap<>();
		List<ImportReport.Outcome> outcomes = new ArrayList<>();
		List<String> replaced = new ArrayList<>();
		Set<String> taken = new HashSet<>();
		for (BackupManifest.Archived repository : selected) {
			String reference = repository.reference();
			RepositoryEntity existing = this.existing(repository.type(), repository.name());
			if (existing == null && taken.add(reference)) {
				targets.put(repository.key(), new Target(newId(), repository.type(), repository.name()));
				outcomes.add(new ImportReport.Outcome(reference, reference, ImportReport.CREATED, null));
				continue;
			}
			String exists = "A " + repository.type() + " repository named " + repository.name() + " exists";
			switch (request.conflict()) {
				case ImportRequest.RENAME -> {
					String name = this.freeName(repository.type(), repository.name(), taken);
					if (name == null) {
						outcomes.add(new ImportReport.Outcome(reference, null, ImportReport.SKIPPED, "No free name with the suffix " + ImportRequest.RENAME_SUFFIX));
					} else {
						Target target = new Target(newId(), repository.type(), name);
						taken.add(target.reference());
						targets.put(repository.key(), target);
						outcomes.add(new ImportReport.Outcome(reference, target.reference(), ImportReport.RENAMED, exists));
					}
				}
				case ImportRequest.REPLACE -> {
					RepositoryClass kind = existing == null ? null : this.repositories.classOf(existing.id());
					if (existing == null || kind == null || !kind.name().equals(repository.kind())) {
						String found = existing == null ? "another repository of the archive" : "a " + Objects.requireNonNull(kind).name().toLowerCase(Locale.ROOT) + " repository";
						outcomes.add(new ImportReport.Outcome(reference, null, ImportReport.SKIPPED, "The archive has a " + repository.type() + " " + repository.kind().toLowerCase(Locale.ROOT)
							+ " repository, this server " + found + ", only a repository of the same type and class is replaced, import it renamed instead"));
					} else {
						taken.add(reference);
						// The id stays, so what refers to the repository from outside the archive refers to the imported one
						targets.put(repository.key(), new Target(existing.id(), repository.type(), repository.name()));
						replaced.add(existing.id());
						outcomes.add(new ImportReport.Outcome(reference, reference, ImportReport.REPLACED, null));
					}
				}
				default -> outcomes.add(new ImportReport.Outcome(reference, null, ImportReport.SKIPPED, exists));
			}
		}
		// A member that is not imported is the repository with its name on this server, its id in the archive is the one of another server
		Map<String, String> members = new HashMap<>();
		for (BackupManifest.Archived repository : selected) {
			if (!targets.containsKey(repository.key())) {
				continue;
			}
			for (int i = 0; i < repository.members().size(); i++) {
				String key = repository.memberKeys().get(i);
				if (targets.containsKey(key)) {
					continue;
				}
				RepositoryEntity member = this.existing(repository.type(), repository.members().get(i));
				if (member == null) {
					warnings.add("The member " + repository.members().get(i) + " of the virtual repository " + repository.reference() + " does not exist and was left out");
				} else {
					members.put(key, member.id());
				}
			}
		}
		return new Plan(false, targets, members, outcomes, replaced, List.of());
	}

	@Nullable
	private RepositoryEntity existing(@NonNull String type, @NonNull String name) throws SqlException {
		RepositoryType parsed = RepositoryType.byId(type);
		return parsed == null ? null : this.repositories.find(parsed, name);
	}

	/**
	 * The name with {@link ImportRequest#RENAME_SUFFIX} and a number if needed, that no repository of the type has, null if none fits the name pattern.<br>
	 */
	@Nullable
	private String freeName(@NonNull String type, @NonNull String name, @NonNull Set<String> taken) throws SqlException {
		for (int number = 1; number < 100; number++) {
			String suffix = ImportRequest.RENAME_SUFFIX + (number == 1 ? "" : "-" + number);
			String base = name.length() + suffix.length() > 64 ? name.substring(0, 64 - suffix.length()) : name;
			String candidate = base + suffix;
			if (RepositoryService.NAME_PATTERN.matcher(candidate).matches() && !taken.contains(RepositoryEntity.reference(type, candidate)) && this.existing(type, candidate) == null) {
				return candidate;
			}
		}
		return null;
	}

	/**
	 * Writes the rows of the current and all further data entries in one transaction.<br>
	 *
	 * @return The number of imported rows per table
	 */
	@NonNull
	private Map<String, Long> importRows(@NonNull TarReader tar, TarReader.@NonNull Entry first, @NonNull BackupManifest manifest, @NonNull Plan plan, @NonNull ImportRequest request,
										 @NonNull Warnings warnings) throws Exception {
		try {
			return this.artifacts.transaction(work -> {
				try {
					return this.importRows(work, tar, first, manifest, plan, request, warnings);
				} catch (IOException e) {
					throw new UncheckedIOException(e);
				} catch (SQLException e) {
					throw new SqlException(e.getMessage(), e);
				}
			});
		} catch (UncheckedIOException e) {
			throw e.getCause();
		}
	}

	@NonNull
	private Map<String, Long> importRows(@NonNull UnitOfWork work, @NonNull TarReader tar, TarReader.@NonNull Entry first, @NonNull BackupManifest manifest, @NonNull Plan plan,
										 @NonNull ImportRequest request, @NonNull Warnings warnings) throws IOException, SQLException, SqlException {
		Connection connection = ((SqlTransaction) work.sql()).getConnection();
		if (plan.full()) {
			try (Statement statement = connection.createStatement()) {
				for (String table : BackupTable.DERIVED) {
					statement.executeUpdate("DELETE FROM " + BackupRows.quote(table));
				}
				for (BackupTable table : BackupTable.ALL.reversed()) {
					statement.executeUpdate("DELETE FROM " + BackupRows.quote(table.name()));
				}
			}
		} else {
			// What refers to a replaced repository from outside the archive is kept: its grants, its scoped webhooks and its membership in other virtual repositories
			for (String id : plan.replaced()) {
				this.repositories.deleteReplaced(work, id, plan.ids(), true);
			}
		}
		Map<String, Long> imported = new LinkedHashMap<>();
		Map<String, Long> read = new HashMap<>();
		TarReader.Entry entry = first;
		while (entry != null) {
			var data = DATA_ENTRY.matcher(entry.name());
			if (!entry.isFile() || !data.matches()) {
				warnings.add("The archive has the entry " + entry.name() + " after its data, it was skipped");
			} else {
				String name = data.group(1);
				Optional<BackupTable> table = BackupTable.byName(name);
				if (table.isEmpty()) {
					warnings.add("The archive has the unknown table " + name + ", it was skipped");
				} else {
					long[] counts = this.importTable(connection, table.get(), tar.content(), plan, request, warnings);
					read.put(name, counts[0]);
					if (counts[1] > 0 || plan.full()) {
						imported.put(name, counts[1]);
					}
				}
			}
			entry = tar.next();
		}
		// The end of a tar archive is two empty blocks, an archive cut off between two entries looks complete, the rows of the manifest tell
		for (Map.Entry<String, Long> table : manifest.tables().entrySet()) {
			if (BackupTable.byName(table.getKey()).isPresent() && !table.getValue().equals(read.getOrDefault(table.getKey(), 0L))) {
				throw new IOException("The archive is incomplete, the table " + table.getKey() + " has " + read.getOrDefault(table.getKey(), 0L) + " of its " + table.getValue() + " rows");
			}
		}
		this.warnQuotas(connection, plan.full() ? null : plan.ids(), warnings);
		return imported;
	}

	/**
	 * Warns about imported repositories whose files exceed their storage quota, the rows of an import are written without the checks of an upload,
	 * so a repository of a server without quota exceeds the quota of this one, further uploads into it are refused until files are deleted.<br>
	 *
	 * @param repositories The ids of the imported repositories, null for all
	 */
	private void warnQuotas(@NonNull Connection connection, @Nullable Set<String> repositories, @NonNull Warnings warnings) throws SQLException {
		String sql = "SELECT s.repository, s.setting_value, coalesce((SELECT sum(f.size) FROM files f WHERE f.repository = s.repository), 0), r.type || '/' || r.name "
			+ "FROM repository_settings s JOIN repositories r ON r.id = s.repository WHERE s.setting_key = ?";
		try (PreparedStatement statement = connection.prepareStatement(sql)) {
			statement.setString(1, ArtifactService.MAX_SIZE.key());
			try (ResultSet result = statement.executeQuery()) {
				while (result.next()) {
					String repository = result.getString(1);
					long used = result.getLong(3);
					Long maxSize;
					try {
						maxSize = Long.parseLong(result.getString(2).strip());
					} catch (NumberFormatException e) {
						continue;
					}
					if ((repositories == null || repositories.contains(repository)) && used > maxSize) {
						warnings.add("The repository " + result.getString(4) + " holds " + used + " bytes after the import, more than its storage quota of " + maxSize + " bytes, "
							+ "uploads into it are refused until files are deleted or the quota is raised");
					}
				}
			}
		}
	}

	/**
	 * Inserts the rows of a table that belong to the plan.<br>
	 *
	 * @return The number of rows read and the number of rows imported
	 */
	private long @NonNull [] importTable(@NonNull Connection connection, @NonNull BackupTable table, @NonNull InputStream content, @NonNull Plan plan, @NonNull ImportRequest request,
										 @NonNull Warnings warnings) throws IOException, SQLException {
		Map<String, Integer> columns = BackupRows.columns(connection, table.name());
		boolean skipTable = !plan.full() && (table.instance() || table.part() == BackupTable.Part.GRANTS && !request.includeGrants());
		Map<String, PreparedStatement> statements = new HashMap<>();
		Map<String, Integer> pending = new HashMap<>();
		Set<String> unknown = new TreeSet<>();
		long read = 0;
		long imported = 0;
		Set<String> unconfirmed = new TreeSet<>();
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(content, StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				if (line.isBlank()) {
					continue;
				}
				read++;
				if (skipTable) {
					continue;
				}
				JsonNode parsed;
				try {
					parsed = Json.parse(line);
				} catch (JacksonException e) {
					throw new IOException("The archive has an invalid row in " + table.name() + ": " + e.getOriginalMessage(), e);
				}
				if (!(parsed instanceof ObjectNode row)) {
					throw new IOException("The archive has an invalid row in " + table.name());
				}
				if (!this.accept(connection, table, row, plan, request, unconfirmed, warnings)) {
					continue;
				}
				List<String> names = new ArrayList<>();
				for (String column : row.propertyNames()) {
					if (columns.containsKey(column)) {
						names.add(column);
					} else {
						unknown.add(column);
					}
				}
				String key = String.join(",", names);
				PreparedStatement statement = statements.get(key);
				if (statement == null) {
					String sql = "INSERT INTO " + BackupRows.quote(table.name()) + " (" + String.join(", ", names.stream().map(BackupRows::quote).toList()) + ") VALUES ("
						+ String.join(", ", Collections.nCopies(names.size(), "?")) + ")";
					statement = connection.prepareStatement(sql);
					statements.put(key, statement);
				}
				for (int i = 0; i < names.size(); i++) {
					try {
						BackupRows.bind(statement, i + 1, columns.get(names.get(i)), row.get(names.get(i)));
					} catch (RuntimeException e) {
						throw new IOException("The archive has an invalid value of " + table.name() + "." + names.get(i) + ": " + e.getMessage(), e);
					}
				}
				statement.addBatch();
				imported++;
				if (pending.merge(key, 1, Integer::sum) >= BATCH) {
					statement.executeBatch();
					pending.put(key, 0);
				}
			}
			for (Map.Entry<String, PreparedStatement> statement : statements.entrySet()) {
				if (pending.getOrDefault(statement.getKey(), 0) > 0) {
					statement.getValue().executeBatch();
				}
			}
		} finally {
			for (PreparedStatement statement : statements.values()) {
				statement.close();
			}
		}
		if (!unknown.isEmpty()) {
			warnings.add("The columns " + String.join(", ", unknown) + " of " + table.name() + " are unknown to this server and were left out");
		}
		if (!unconfirmed.isEmpty()) {
			warnings.add("The grants of " + String.join(", ", unconfirmed) + " were skipped, a user or group of the archive is matched by name only and may be someone else on this server, "
				+ "import again with the subjects to grant in grantSubjects");
		}
		return new long[] { read, imported };
	}

	/**
	 * Whether a row is imported, maps the repository of the row to the id of its target.<br>
	 */
	private boolean accept(@NonNull Connection connection, @NonNull BackupTable table, @NonNull ObjectNode row, @NonNull Plan plan, @NonNull ImportRequest request, @NonNull Set<String> unconfirmed,
						   @NonNull Warnings warnings) throws SQLException, IOException {
		String column = table.repositoryColumn();
		boolean repositories = "repositories".equals(table.name());
		// An archive of a server without ids refers to the repositories by their names
		String keyColumn = repositories && !row.hasNonNull("id") ? "name" : column;
		String repository = keyColumn == null || !row.hasNonNull(keyColumn) ? null : row.get(keyColumn).asString();
		String reference = repository;
		if (column != null) {
			Target target = repository == null ? null : plan.targets().get(repository);
			if (target == null && !plan.full()) {
				return false;
			}
			if (target != null) {
				row.put(column, target.id());
				if (repositories) {
					row.put("name", target.name());
				}
				repository = target.id();
				reference = target.reference();
			}
		}
		switch (table.name()) {
			// Only a full restore has the rows of these tables, they only change for an archive without ids
			case "audit_log" -> {
				Target target = plan.targets().get(row.path("repository").asString(""));
				if (target != null) {
					row.put("repository", target.reference());
				}
			}
			case "mail_notifications" -> {
				if (row.hasNonNull("repositories")) {
					row.put("repositories", String.join(",", Arrays.stream(row.get("repositories").asString().split(",")).map(key -> {
						Target target = plan.targets().get(key);
						return target == null ? key : target.id();
					}).toList()));
				}
			}
			case "virtual_members" -> {
				String member = row.path("member").asString("");
				Target target = plan.targets().get(member);
				String id = target == null ? plan.members().get(member) : target.id();
				if (id != null) {
					row.put("member", id);
				} else if (!plan.full()) {
					return false;
				}
			}
			case "access_grants" -> {
				if (!plan.full() && !"*".equals(repository)) {
					String type = row.path("subject_type").asString("");
					String subject = row.path("subject").asString("");
					if (!request.grantSubjects().contains(type + ":" + subject)) {
						unconfirmed.add(type + ":" + subject);
						return false;
					}
					// The grants of a replaced repository are kept, a grant of the archive for the same subject and pattern does not replace it
					if (exists(connection, "SELECT 1 FROM access_grants WHERE repository = ? AND subject_type = ? AND subject = ? AND pattern = ?", repository, type, subject, row.path("pattern").asString(""))) {
						return false;
					}
					String sql = "group".equals(type) ? "SELECT 1 FROM user_groups WHERE name = ?" : "SELECT 1 FROM users WHERE username = ?";
					if (!exists(connection, sql, subject)) {
						warnings.add("The grant of the " + type + " " + subject + " on " + reference + " was skipped, the " + type + " does not exist");
						return false;
					}
				}
			}
			case "files" -> {
				String sha256 = row.path("sha256").asString("");
				if (!BLOB_ENTRY.matcher("blobs/" + sha256).matches() || !this.artifacts.blobStore().exists(sha256)) {
					warnings.add("The file " + row.path("path").asString("") + " of " + reference + " was skipped, its content is missing from the archive");
					return false;
				}
			}
			default -> {}
		}
		return true;
	}

	private static boolean exists(@NonNull Connection connection, @NonNull String sql, @NonNull String @NonNull ... values) throws SQLException {
		try (PreparedStatement statement = connection.prepareStatement(sql)) {
			for (int i = 0; i < values.length; i++) {
				statement.setString(i + 1, values[i]);
			}
			try (ResultSet result = statement.executeQuery()) {
				return result.next();
			}
		}
	}

	/**
	 * Applies what lives outside of the database once the rows were committed: the cached values, the restored settings, the signing keys and the pepper.<br>
	 */
	@NonNull
	private Result finish(@NonNull BackupManifest manifest, @NonNull Plan plan, @NonNull ImportRequest request, @NonNull Map<String, byte[]> secrets, @NonNull Map<String, Long> rows,
						  long stored, long present, @NonNull Warnings warnings) throws SqlException {
		Set<String> evicted = new HashSet<>(plan.previous());
		evicted.addAll(plan.ids());
		for (String id : evicted) {
			this.repositories.evict(id);
		}
		this.auth.invalidateCache();
		if (plan.full()) {
			this.settings.reload();
			for (SigningKey.Purpose purpose : SigningKeys.PURPOSES) {
				byte[] key = secrets.get(purpose.fileName());
				if (key == null) {
					continue;
				}
				if (this.signingKeys.isConfigured(purpose)) {
					warnings.add("The " + purpose.label() + " signing key of the backup was not restored, this server has " + purpose.keyVariable() + " configured");
					continue;
				}
				try {
					this.signingKeys.restore(purpose, new String(key, StandardCharsets.US_ASCII));
				} catch (IllegalStateException e) {
					warnings.add(Objects.requireNonNullElse(e.getMessage(), "The " + purpose.label() + " signing key could not be restored"));
				}
			}
			byte[] pepper = secrets.get("pepper");
			if (pepper == null) {
				warnings.add("The backup has no password pepper, its passwords only verify if this server has the pepper of the backed up server");
			} else {
				byte[] secret = Base64.getDecoder().decode(new String(pepper, StandardCharsets.US_ASCII).strip());
				if (!this.pepper.matches(secret)) {
					try {
						this.pepper.replace(secret, this.config.storagePath());
						// The storage locations are not part of the backup, their secrets were encrypted with the replaced pepper
						this.storage.resealCredentials();
					} catch (IOException e) {
						LOGGER.error("Failed to store the restored password pepper", e);
						warnings.add("The password pepper of the backup could not be stored, the restored passwords do not verify until it is configured with " + EnvKeys.PASSWORD_PEPPER + ": " + e.getMessage());
					}
				}
			}
		}
		// The archive carries the upstream passwords and webhook secrets decrypted, they are encrypted with the pepper of this server
		this.repositories.sealCredentials();
		this.webhooks.sealCredentials();
		return new Result(manifest, plan.outcomes(), rows, stored, present);
	}

	/**
	 * @param full Whether the instance is restored
	 * @param targets What each imported repository of the archive is imported as, by the {@link BackupManifest.Archived#key() key} its rows refer to it with
	 * @param members The ids of the repositories of this server that are members of an imported virtual repository, by the key of the member in the archive
	 * @param outcomes What happens to each repository of the archive
	 * @param replaced The ids of the existing repositories that are deleted before the import
	 * @param previous The ids of the repositories of the instance before a full restore
	 */
	private record Plan(boolean full, @NonNull Map<String, Target> targets, @NonNull Map<String, String> members, @NonNull List<ImportReport.Outcome> outcomes, @NonNull List<String> replaced,
						@NonNull List<String> previous) {

		@NonNull
		Set<String> ids() {
			return this.targets.values().stream().map(Target::id).collect(java.util.stream.Collectors.toSet());
		}
	}

	/**
	 * The repository an archived repository becomes on this server.<br>
	 */
	private record Target(@NonNull String id, @NonNull String type, @NonNull String name) {

		@NonNull
		String reference() {
			return RepositoryEntity.reference(this.type, this.name);
		}
	}

	private enum BlobResult {
		STORED, PRESENT, SKIPPED
	}
	
	/**
	 * What an import did.<br>
	 */
	record Result(@NonNull BackupManifest manifest, @NonNull List<ImportReport.Outcome> repositories, @NonNull Map<String, Long> rows, long blobs, long blobsPresent) {}
}
