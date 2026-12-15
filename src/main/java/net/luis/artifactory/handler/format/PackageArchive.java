package net.luis.artifactory.handler.format;

import net.luis.artifactory.util.TarReader;
import org.jspecify.annotations.NonNull;

import java.io.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Reads single files from the archives of packages (jars, wheels, nupkgs, module zips, npm tarballs, crates and source distributions).<br>
 * Only the selected entries are decompressed and every entry is read up to a limit, so a crafted archive can not make the server extract more than that.<br>
 */
final class PackageArchive {

	/**
	 * The maximum number of decompressed bytes a tar archive is scanned for its entries, the rest of a larger archive is not read.<br>
	 */
	static final long MAX_TAR_SCAN = 512L * 1024 * 1024;

	private PackageArchive() {}

	/**
	 * Reads the zip entries the selector accepts.<br>
	 *
	 * @param limit The maximum number of bytes read of each entry, a longer entry is returned with exactly {@code limit + 1} bytes so the caller can tell it was cut off
	 * @return The selected entries by name in the order of the archive
	 */
	@NonNull
	static Map<String, byte[]> zip(@NonNull Path file, @NonNull Predicate<String> select, int limit) throws IOException {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		try (ZipFile zip = new ZipFile(file.toFile())) {
			for (ZipEntry entry : Collections.list(zip.entries())) {
				if (entry.isDirectory() || !select.test(entry.getName())) {
					continue;
				}
				try (InputStream input = zip.getInputStream(entry)) {
					entries.put(entry.getName(), input.readNBytes(limit + 1));
				}
			}
		}
		return entries;
	}

	/**
	 * Reads the entries of a tar archive the selector accepts, gzip compressed if the archive starts with the gzip magic.<br>
	 *
	 * @param limit The maximum number of bytes read of each entry, a longer entry is returned with exactly {@code limit + 1} bytes
	 * @return The selected entries by name, without leading {@code ./}, in the order of the archive
	 */
	@NonNull
	static Map<String, byte[]> tar(@NonNull Path file, @NonNull Predicate<String> select, int limit) throws IOException {
		Map<String, byte[]> entries = new LinkedHashMap<>();
		try (TarReader tar = new TarReader(new BoundedInput(decompressed(file), MAX_TAR_SCAN))) {
			TarReader.Entry entry;
			while ((entry = tar.next()) != null) {
				if (entry.isFile() && select.test(entry.name())) {
					entries.put(entry.name(), tar.content().readNBytes(limit + 1));
				}
			}
		} catch (EOFException e) {
			// The scan limit was reached, the entries found until then are used
		}
		return entries;
	}

	/**
	 * Opens a tar archive, decompressing it if it is gzip compressed.<br>
	 */
	@NonNull
	static InputStream decompressed(@NonNull Path file) throws IOException {
		InputStream input = new BufferedInputStream(Files.newInputStream(file));
		input.mark(2);
		int first = input.read();
		int second = input.read();
		input.reset();
		if (first == 0x1f && second == 0x8b) {
			return new GZIPInputStream(input);
		}
		return input;
	}

	/**
	 * Limits a stream to a number of bytes, reading past the limit fails with the exception of the supplier instead of ending the stream silently.<br>
	 */
	@NonNull
	static InputStream limited(@NonNull InputStream input, long limit, @NonNull Supplier<? extends RuntimeException> exceeded) {
		return new FilterInputStream(input) {
			private long remaining = limit;
			
			@Override
			public int read() throws IOException {
				int value = super.read();
				if (value >= 0 && --this.remaining < 0) {
					throw exceeded.get();
				}
				return value;
			}
			
			@Override
			public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
				int read = super.read(buffer, offset, length);
				if (read > 0 && (this.remaining -= read) < 0) {
					throw exceeded.get();
				}
				return read;
			}
			
			@Override
			public long skip(long count) throws IOException {
				long skipped = super.skip(count);
				if ((this.remaining -= skipped) < 0) {
					throw exceeded.get();
				}
				return skipped;
			}
		};
	}

	/**
	 * Whether a zip file starts with the magic of a local file header.<br>
	 */
	static boolean isZip(@NonNull Path file) throws IOException {
		try (InputStream input = Files.newInputStream(file)) {
			byte[] magic = input.readNBytes(4);
			return magic.length == 4 && magic[0] == 'P' && magic[1] == 'K' && magic[2] == 3 && magic[3] == 4;
		}
	}

	/**
	 * The directory depth of an entry name, 0 for an entry at the root.<br>
	 */
	static int depth(@NonNull String name) {
		int depth = 0;
		for (int i = 0; i < name.length(); i++) {
			if (name.charAt(i) == '/') {
				depth++;
			}
		}
		return depth;
	}

	/**
	 * The file name of an entry without its directories.<br>
	 */
	@NonNull
	static String fileName(@NonNull String name) {
		return name.substring(name.lastIndexOf('/') + 1);
	}

	/**
	 * Ends a stream after a number of bytes with an {@link EOFException}, so a scan stops at the limit instead of reading a whole archive.<br>
	 */
	private static final class BoundedInput extends FilterInputStream {

		private long remaining;

		private BoundedInput(@NonNull InputStream input, long limit) {
			super(input);
			this.remaining = limit;
		}

		@Override
		public int read() throws IOException {
			if (this.remaining <= 0) {
				return -1;
			}
			int value = super.read();
			if (value >= 0) {
				this.remaining--;
			}
			return value;
		}

		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			if (this.remaining <= 0) {
				return -1;
			}
			int read = super.read(buffer, offset, (int) Math.min(length, this.remaining));
			if (read > 0) {
				this.remaining -= read;
			}
			return read;
		}

		@Override
		public long skip(long count) throws IOException {
			long skipped = super.skip(Math.min(count, this.remaining));
			this.remaining -= skipped;
			return skipped;
		}
	}
}
