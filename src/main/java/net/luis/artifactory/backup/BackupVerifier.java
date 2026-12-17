package net.luis.artifactory.backup;

import net.luis.artifactory.util.TarReader;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * Reads a whole archive without importing it, so a backup can be checked before it is needed.<br>
 * <p>
 *     The archive is decrypted and read to its end like an import reads it, every blob is compared with its sha256 and the rows of every table are counted against the manifest.
 *     Nothing is written, so a verification needs neither the disk space nor the transaction of an import and can run on any archive at any time.
 * </p>
 */
final class BackupVerifier {

	private static final Pattern BLOB_ENTRY = Pattern.compile("blobs/([a-f0-9]{64})");
	private static final Pattern DATA_ENTRY = Pattern.compile("data/([a-z_]+)\\.jsonl");

	private BackupVerifier() {}

	@NonNull
	private static MessageDigest sha256() {
		try {
			return MessageDigest.getInstance("SHA-256");
		} catch (NoSuchAlgorithmException e) {
			throw new IllegalStateException("Missing digest algorithm SHA-256", e);
		}
	}

	/**
	 * Reads the archive to its end.<br>
	 *
	 * @param passphrase The passphrase of an encrypted archive
	 * @return The number of verified blobs and rows
	 * @throws IOException If the archive is damaged, incomplete or does not match its manifest
	 * @throws IllegalArgumentException If the archive is encrypted and no passphrase is given or this server can not read it
	 */
	@NonNull
	static Result verify(@NonNull Path archive, @Nullable String passphrase, @NonNull Progress progress, @NonNull BooleanSupplier cancelled) throws Exception {
		progress.total(Files.size(archive));
		progress.phase("verify");
		try (TarReader tar = new TarReader(BackupImporter.open(archive, passphrase, progress))) {
			BackupManifest manifest = BackupImporter.readManifest(tar);
			BackupImporter.check(manifest);
			long blobs = 0;
			long blobBytes = 0;
			Map<String, Long> rows = new HashMap<>();
			byte[] buffer = new byte[64 * 1024];
			TarReader.Entry entry;
			while ((entry = tar.next()) != null) {
				if (cancelled.getAsBoolean()) {
					throw new InterruptedException("The verification was cancelled");
				}
				if (!entry.isFile()) {
					continue;
				}
				var blob = BLOB_ENTRY.matcher(entry.name());
				if (blob.matches()) {
					MessageDigest digest = sha256();
					try (InputStream content = tar.content()) {
						int read;
						while ((read = content.read(buffer)) != -1) {
							digest.update(buffer, 0, read);
							blobBytes += read;
						}
					}
					if (!HexFormat.of().formatHex(digest.digest()).equals(blob.group(1))) {
						throw new IOException("The blob " + blob.group(1) + " of the archive does not match its sha256, the archive is damaged");
					}
					blobs++;
					continue;
				}
				var data = DATA_ENTRY.matcher(entry.name());
				if (data.matches()) {
					rows.put(data.group(1), countRows(tar.content()));
				}
			}
			if (blobs != manifest.blobs()) {
				throw new IOException("The archive has " + blobs + " of its " + manifest.blobs() + " blobs, it is incomplete");
			}
			for (Map.Entry<String, Long> table : manifest.tables().entrySet()) {
				long read = rows.getOrDefault(table.getKey(), 0L);
				if (read != table.getValue()) {
					throw new IOException("The archive is incomplete, the table " + table.getKey() + " has " + read + " of its " + table.getValue() + " rows");
				}
			}
			return new Result(manifest, blobs, blobBytes, rows.values().stream().mapToLong(Long::longValue).sum());
		}
	}

	private static long countRows(@NonNull InputStream content) throws IOException {
		long rows = 0;
		try (BufferedReader reader = new BufferedReader(new InputStreamReader(content, StandardCharsets.UTF_8))) {
			String line;
			while ((line = reader.readLine()) != null) {
				if (!line.isBlank()) {
					rows++;
				}
			}
		}
		return rows;
	}

	/**
	 * @param manifest The manifest of the archive
	 * @param blobs The number of blobs whose sha256 matched
	 * @param blobBytes The size of the blobs
	 * @param rows The number of rows of all tables
	 */
	record Result(@NonNull BackupManifest manifest, long blobs, long blobBytes, long rows) {}
}
