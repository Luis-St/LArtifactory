package net.luis.artifactory.util;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Reads the entries of a tar archive one after the other from a stream, without extracting anything to disk.<br>
 * <p>
 *     Understands the ustar name prefix, GNU long names ({@code L}) and the path of pax headers ({@code x}),
 *     the formats {@code npm pack}, {@code cargo package}, Python build backends and {@code docker save} write.
 *     Sizes beyond the octal field are read in the base-256 encoding of GNU tar, so a layer of an image may be larger than 8 GiB.
 * </p>
 */
public final class TarReader implements Closeable {

	private static final int BLOCK = 512;
	/**
	 * The maximum size of a long name or a pax header, a larger one is no archive of a package.<br>
	 */
	private static final int MAX_HEADER_SIZE = 1024 * 1024;
	private final InputStream input;
	private long remaining;
	private long padding;

	public TarReader(@NonNull InputStream input) {
		this.input = Objects.requireNonNull(input, "Input must not be null");
	}

	@NonNull
	private static String cString(byte @NonNull [] buffer, int offset, int length) {
		int end = offset;
		while (end < offset + length && buffer[end] != 0) {
			end++;
		}
		return new String(buffer, offset, end - offset, StandardCharsets.UTF_8);
	}

	private static long number(byte @NonNull [] buffer, int offset, int length) throws IOException {
		if ((buffer[offset] & 0x80) != 0) {
			// Base-256 of GNU tar, the first byte only carries the marker bit
			long value = buffer[offset] & 0x7f;
			for (int i = offset + 1; i < offset + length; i++) {
				if (value > (Long.MAX_VALUE >> 8)) {
					throw new IOException("Malformed tar header, the size is too large");
				}
				value = (value << 8) | (buffer[i] & 0xff);
			}
			return value;
		}
		String text = cString(buffer, offset, length).strip();
		if (text.isEmpty()) {
			return 0;
		}
		try {
			return Long.parseLong(text, 8);
		} catch (NumberFormatException e) {
			throw new IOException("Malformed tar header");
		}
	}

	private static boolean isZero(byte @NonNull [] block) {
		for (byte value : block) {
			if (value != 0) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Returns the {@code path} record of a pax header, null if it has none.<br>
	 */
	@Nullable
	private static String paxPath(@NonNull String records) {
		int position = 0;
		while (position < records.length()) {
			int space = records.indexOf(' ', position);
			if (space < 0) {
				return null;
			}
			int length;
			try {
				length = Integer.parseInt(records.substring(position, space));
			} catch (NumberFormatException e) {
				return null;
			}
			if (length <= 0 || position + length > records.length()) {
				return null;
			}
			String record = records.substring(space + 1, position + length - 1);
			if (record.startsWith("path=")) {
				return record.substring("path=".length());
			}
			position += length;
		}
		return null;
	}

	/**
	 * Normalizes an entry name, {@code ./package/a} and {@code package/a} name the same entry.<br>
	 */
	@NonNull
	private static String normalize(@NonNull String name) {
		String result = name;
		while (result.startsWith("./")) {
			result = result.substring(2);
		}
		while (result.startsWith("/")) {
			result = result.substring(1);
		}
		return result;
	}

	private void skip(long count) throws IOException {
		this.input.skipNBytes(count);
	}

	/**
	 * Moves to the next entry, the rest of the current entry is skipped.<br>
	 *
	 * @return The entry, null at the end of the archive
	 */
	@Nullable
	public Entry next() throws IOException {
		this.skip(this.remaining + this.padding);
		this.remaining = 0;
		this.padding = 0;
		String longName = null;
		while (true) {
			byte[] header = this.input.readNBytes(BLOCK);
			if (header.length == 0 || isZero(header)) {
				return null;
			}
			if (header.length < BLOCK) {
				throw new EOFException("Truncated tar header");
			}
			long size = number(header, 124, 12);
			if (size < 0) {
				throw new IOException("Malformed tar header");
			}
			long padded = (size + BLOCK - 1) / BLOCK * BLOCK;
			char type = (char) header[156];
			if (type == 'L' || type == 'x') {
				if (size > MAX_HEADER_SIZE) {
					throw new IOException("Tar header extension is too large");
				}
				byte[] data = this.input.readNBytes((int) size);
				if (data.length < size) {
					throw new EOFException("Truncated tar header extension");
				}
				this.skip(padded - size);
				String text = new String(data, StandardCharsets.UTF_8);
				String name = type == 'L' ? cString(data, 0, data.length) : paxPath(text);
				if (name != null) {
					longName = name;
				}
				continue;
			}
			if (type == 'g') {
				this.skip(padded);
				continue;
			}
			String name = cString(header, 0, 100);
			if (cString(header, 257, 6).startsWith("ustar")) {
				String prefix = cString(header, 345, 155);
				if (!prefix.isEmpty()) {
					name = prefix + "/" + name;
				}
			}
			if (longName != null) {
				name = longName;
			}
			this.remaining = size;
			this.padding = padded - size;
			return new Entry(normalize(name), size, type == 0 ? '0' : type);
		}
	}

	/**
	 * The content of the current entry, it ends with the entry.<br>
	 */
	@NonNull
	public InputStream content() {
		return new InputStream() {
			@Override
			public int read() throws IOException {
				if (TarReader.this.remaining <= 0) {
					return -1;
				}
				int value = TarReader.this.input.read();
				if (value < 0) {
					throw new EOFException("Truncated tar entry");
				}
				TarReader.this.remaining--;
				return value;
			}

			@Override
			public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
				if (TarReader.this.remaining <= 0) {
					return -1;
				}
				int read = TarReader.this.input.read(buffer, offset, (int) Math.min(length, TarReader.this.remaining));
				if (read < 0) {
					throw new EOFException("Truncated tar entry");
				}
				TarReader.this.remaining -= read;
				return read;
			}

			@Override
			public void close() {}
		};
	}

	/**
	 * Reads the content of the current entry if it is not larger than the limit.<br>
	 *
	 * @return The content, null if the entry is larger than the limit
	 */
	public byte @Nullable [] read(int max) throws IOException {
		if (this.remaining > max) {
			return null;
		}
		return this.content().readAllBytes();
	}

	@Override
	public void close() throws IOException {
		this.input.close();
	}

	/**
	 * An entry of the archive.<br>
	 *
	 * @param name The path of the entry without leading {@code ./}
	 * @param size The size of the content in bytes
	 * @param type The type flag, {@code 0} for a regular file
	 */
	public record Entry(@NonNull String name, long size, char type) {

		public boolean isFile() {
			return this.type == '0' || this.type == '7';
		}
	}
}
