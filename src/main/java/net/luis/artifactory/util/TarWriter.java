package net.luis.artifactory.util;

import org.jspecify.annotations.NonNull;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/**
 * Writes a tar archive entry by entry to a stream, the counterpart of {@link TarReader}.<br>
 * <p>
 *     Entries are regular files in the ustar format, their size has to be known before the content is written.
 *     Sizes beyond the octal field (8 GiB) are written in the base-256 encoding of GNU tar, which {@link TarReader} and GNU tar read.
 *     Names longer than the name field are rejected, the writer is meant for archives whose names it chooses itself.
 * </p>
 */
public final class TarWriter implements Closeable {

	private static final int BLOCK = 512;
	private static final int NAME_LENGTH = 100;
	private static final long MAX_OCTAL_SIZE = 077777777777L;
	private final OutputStream output;
	private boolean finished;

	public TarWriter(@NonNull OutputStream output) {
		this.output = Objects.requireNonNull(output, "Output must not be null");
	}

	/**
	 * Builds the header block of a regular file.<br>
	 *
	 * @throws IllegalArgumentException If the name does not fit the name field or the size is negative
	 */
	static byte @NonNull [] header(@NonNull String name, long size, long modified) {
		byte[] nameBytes = name.getBytes(StandardCharsets.UTF_8);
		if (nameBytes.length == 0 || nameBytes.length > NAME_LENGTH) {
			throw new IllegalArgumentException("The name of a tar entry must have between 1 and " + NAME_LENGTH + " bytes: " + name);
		}
		if (size < 0) {
			throw new IllegalArgumentException("The size of a tar entry must not be negative");
		}
		byte[] header = new byte[BLOCK];
		System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
		octal(header, 100, 8, 0644);
		octal(header, 108, 8, 0);
		octal(header, 116, 8, 0);
		if (size > MAX_OCTAL_SIZE) {
			// Base-256 of GNU tar, the marker bit and the size in the remaining eleven bytes
			header[124] = (byte) 0x80;
			long value = size;
			for (int i = 124 + 11; i > 124; i--) {
				header[i] = (byte) (value & 0xff);
				value >>>= 8;
			}
		} else {
			octal(header, 124, 12, size);
		}
		octal(header, 136, 12, Math.max(0, modified));
		header[156] = '0';
		System.arraycopy("ustar\0".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 6);
		header[263] = '0';
		header[264] = '0';
		// The checksum is computed with the checksum field filled with spaces
		for (int i = 148; i < 156; i++) {
			header[i] = ' ';
		}
		long checksum = 0;
		for (byte value : header) {
			checksum += value & 0xff;
		}
		byte[] text = String.format("%06o\0 ", checksum).getBytes(StandardCharsets.US_ASCII);
		System.arraycopy(text, 0, header, 148, 8);
		return header;
	}

	private static void octal(byte @NonNull [] header, int offset, int length, long value) {
		byte[] text = String.format("%0" + (length - 1) + "o\0", value).getBytes(StandardCharsets.US_ASCII);
		System.arraycopy(text, 0, header, offset, length);
	}

	/**
	 * Writes a regular file with the content of the stream, which must provide exactly the given number of bytes.<br>
	 *
	 * @param modified The modification time in seconds since the epoch
	 * @throws IOException If the stream ends early or provides more bytes than the size
	 */
	public void file(@NonNull String name, long size, long modified, @NonNull InputStream content) throws IOException {
		Objects.requireNonNull(content, "Content must not be null");
		if (this.finished) {
			throw new IllegalStateException("The archive is finished");
		}
		this.output.write(header(name, size, modified));
		byte[] buffer = new byte[64 * 1024];
		long remaining = size;
		while (remaining > 0) {
			int read = content.read(buffer, 0, (int) Math.min(buffer.length, remaining));
			if (read < 0) {
				throw new EOFException("The content of " + name + " ended " + remaining + " bytes before its size");
			}
			this.output.write(buffer, 0, read);
			remaining -= read;
		}
		if (content.read() >= 0) {
			throw new IOException("The content of " + name + " is larger than its size " + size);
		}
		long padding = (BLOCK - size % BLOCK) % BLOCK;
		this.output.write(new byte[(int) padding]);
	}

	public void file(@NonNull String name, byte @NonNull [] content, long modified) throws IOException {
		this.file(name, content.length, modified, new ByteArrayInputStream(content));
	}

	/**
	 * Writes the two empty blocks that end the archive and flushes the stream, the stream stays open.<br>
	 */
	public void finish() throws IOException {
		if (!this.finished) {
			this.output.write(new byte[2 * BLOCK]);
			this.output.flush();
			this.finished = true;
		}
	}

	@Override
	public void close() throws IOException {
		this.finish();
		this.output.close();
	}
}
