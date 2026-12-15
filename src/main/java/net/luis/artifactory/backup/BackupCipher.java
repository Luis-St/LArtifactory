package net.luis.artifactory.backup;

import org.jspecify.annotations.NonNull;

import javax.crypto.*;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Objects;

/**
 * Encrypts a backup archive with a passphrase, in segments of AES-256-GCM, so an archive of any size is encrypted and decrypted as a stream.<br>
 * <p>
 *     The key is derived from the passphrase with PBKDF2 (HMAC-SHA256) and a random salt, the header stores the salt, the iterations and a random nonce prefix.
 *     The plain archive is split into segments of {@link #SEGMENT} bytes, each encrypted on its own with the nonce prefix, its number and whether it is the last one.
 *     A single GCM operation over the whole archive would have to be buffered completely before its tag can be checked,
 *     the segments are checked one by one, and the number and the last flag in the nonce reject reordered, dropped or truncated segments.
 *     The header is the additional data of every segment, so a changed header fails the first segment.
 * </p>
 */
public final class BackupCipher {

	private static final byte[] MAGIC = "LABENC".getBytes(StandardCharsets.US_ASCII);
	private static final int VERSION = 1;
	/**
	 * The iterations of new archives, the recommendation of OWASP for PBKDF2-HMAC-SHA256.<br>
	 */
	static final int ITERATIONS = 600_000;
	/**
	 * The most iterations an archive may ask for, more would let a crafted archive keep the server busy.<br>
	 */
	private static final int MAX_ITERATIONS = 10_000_000;
	private static final int MIN_ITERATIONS = 100_000;
	static final int SEGMENT = 1024 * 1024;
	private static final int SALT = 16;
	private static final int NONCE_PREFIX = 7;
	private static final int TAG_BITS = 128;
	private static final int TAG = TAG_BITS / 8;
	private static final int HEADER = MAGIC.length + 1 + 4 + SALT + NONCE_PREFIX;
	private static final SecureRandom RANDOM = new SecureRandom();

	private BackupCipher() {}

	/**
	 * Whether the start of a file is the header of an encrypted archive.<br>
	 */
	public static boolean isEncrypted(byte @NonNull [] start) {
		return start.length >= MAGIC.length && Arrays.equals(start, 0, MAGIC.length, MAGIC, 0, MAGIC.length);
	}

	/**
	 * Whether the file is an encrypted archive.<br>
	 */
	public static boolean isEncrypted(@NonNull File file) throws IOException {
		try (InputStream input = new FileInputStream(file)) {
			return isEncrypted(input.readNBytes(MAGIC.length));
		}
	}

	@NonNull
	private static SecretKey key(@NonNull String passphrase, byte @NonNull [] salt, int iterations) throws GeneralSecurityException {
		char[] chars = passphrase.toCharArray();
		try {
			PBEKeySpec spec = new PBEKeySpec(chars, salt, iterations, 256);
			try {
				return new SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(), "AES");
			} finally {
				spec.clearPassword();
			}
		} finally {
			Arrays.fill(chars, '\0');
		}
	}

	private static byte @NonNull [] nonce(byte @NonNull [] prefix, int segment, boolean last) {
		return ByteBuffer.allocate(12).put(prefix).putInt(segment).put((byte) (last ? 1 : 0)).array();
	}

	/**
	 * Wraps the output in an encrypting stream, closing it writes the last segment and closes the output.<br>
	 */
	@NonNull
	public static OutputStream encrypt(@NonNull OutputStream output, @NonNull String passphrase) throws IOException {
		return encrypt(output, passphrase, ITERATIONS);
	}

	@NonNull
	static OutputStream encrypt(@NonNull OutputStream output, @NonNull String passphrase, int iterations) throws IOException {
		Objects.requireNonNull(output, "Output must not be null");
		Objects.requireNonNull(passphrase, "Passphrase must not be null");
		byte[] salt = new byte[SALT];
		byte[] prefix = new byte[NONCE_PREFIX];
		RANDOM.nextBytes(salt);
		RANDOM.nextBytes(prefix);
		byte[] header = ByteBuffer.allocate(HEADER).put(MAGIC).put((byte) VERSION).putInt(iterations).put(salt).put(prefix).array();
		SecretKey key;
		try {
			key = key(passphrase, salt, iterations);
		} catch (GeneralSecurityException e) {
			throw new IOException("Failed to derive the key of the archive", e);
		}
		output.write(header);
		return new EncryptingStream(output, key, header, prefix);
	}

	/**
	 * Wraps the input of an encrypted archive in a decrypting stream.<br>
	 *
	 * @throws WrongPassphraseException If the passphrase does not decrypt the first segment
	 * @throws IOException If the input is no encrypted archive
	 */
	@NonNull
	public static InputStream decrypt(@NonNull InputStream input, @NonNull String passphrase) throws IOException {
		Objects.requireNonNull(input, "Input must not be null");
		Objects.requireNonNull(passphrase, "Passphrase must not be null");
		byte[] header = input.readNBytes(HEADER);
		if (header.length < HEADER || !isEncrypted(header)) {
			throw new IOException("The archive is not encrypted");
		}
		ByteBuffer buffer = ByteBuffer.wrap(header, MAGIC.length, HEADER - MAGIC.length);
		int version = buffer.get();
		if (version != VERSION) {
			throw new IOException("The archive is encrypted with the unknown version " + version);
		}
		int iterations = buffer.getInt();
		if (iterations < MIN_ITERATIONS || iterations > MAX_ITERATIONS) {
			throw new IOException("The archive asks for " + iterations + " key iterations, allowed are " + MIN_ITERATIONS + " to " + MAX_ITERATIONS);
		}
		byte[] salt = new byte[SALT];
		byte[] prefix = new byte[NONCE_PREFIX];
		buffer.get(salt).get(prefix);
		SecretKey key;
		try {
			key = key(passphrase, salt, iterations);
		} catch (GeneralSecurityException e) {
			throw new IOException("Failed to derive the key of the archive", e);
		}
		DecryptingStream stream = new DecryptingStream(input, key, header, prefix);
		// The first segment is read right away, so a wrong passphrase is reported before anything was read from the archive
		stream.fill();
		return stream;
	}

	/**
	 * The passphrase does not decrypt the archive, or the archive was changed.<br>
	 */
	public static final class WrongPassphraseException extends IOException {

		WrongPassphraseException() {
			super("The passphrase is wrong or the archive was changed");
		}
	}

	private static final class EncryptingStream extends OutputStream {

		private final OutputStream output;
		private final SecretKey key;
		private final byte[] header;
		private final byte[] prefix;
		private final byte[] buffer = new byte[SEGMENT];
		private int length;
		private int segment;
		private boolean closed;

		private EncryptingStream(@NonNull OutputStream output, @NonNull SecretKey key, byte @NonNull [] header, byte @NonNull [] prefix) {
			this.output = output;
			this.key = key;
			this.header = header;
			this.prefix = prefix;
		}

		@Override
		public void write(int value) throws IOException {
			this.write(new byte[] { (byte) value }, 0, 1);
		}

		@Override
		public void write(byte @NonNull [] data, int offset, int count) throws IOException {
			Objects.checkFromIndexSize(offset, count, data.length);
			if (this.closed) {
				throw new IOException("The stream is closed");
			}
			while (count > 0) {
				// A full segment is only written once more data follows, the last segment has to be marked as such
				if (this.length == SEGMENT) {
					this.segment(false);
				}
				int chunk = Math.min(count, SEGMENT - this.length);
				System.arraycopy(data, offset, this.buffer, this.length, chunk);
				this.length += chunk;
				offset += chunk;
				count -= chunk;
			}
		}

		private void segment(boolean last) throws IOException {
			if (this.segment == Integer.MAX_VALUE) {
				throw new IOException("The archive is too large to be encrypted");
			}
			byte[] encrypted;
			try {
				Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
				cipher.init(Cipher.ENCRYPT_MODE, this.key, new GCMParameterSpec(TAG_BITS, nonce(this.prefix, this.segment, last)));
				cipher.updateAAD(this.header);
				encrypted = cipher.doFinal(this.buffer, 0, this.length);
			} catch (GeneralSecurityException e) {
				throw new IOException("Failed to encrypt the archive", e);
			}
			this.output.write(last ? 1 : 0);
			this.output.write(ByteBuffer.allocate(4).putInt(encrypted.length).array());
			this.output.write(encrypted);
			this.segment++;
			this.length = 0;
		}

		@Override
		public void flush() throws IOException {
			this.output.flush();
		}

		@Override
		public void close() throws IOException {
			if (this.closed) {
				return;
			}
			this.closed = true;
			try {
				this.segment(true);
				this.output.flush();
			} finally {
				this.output.close();
			}
		}
	}

	private static final class DecryptingStream extends InputStream {

		private final InputStream input;
		private final SecretKey key;
		private final byte[] header;
		private final byte[] prefix;
		private byte[] plain = new byte[0];
		private int position;
		private int segment;
		private boolean last;

		private DecryptingStream(@NonNull InputStream input, @NonNull SecretKey key, byte @NonNull [] header, byte @NonNull [] prefix) {
			this.input = input;
			this.key = key;
			this.header = header;
			this.prefix = prefix;
		}

		/**
		 * Decrypts the next segment, returns false after the last one.<br>
		 */
		private boolean fill() throws IOException {
			while (this.position >= this.plain.length) {
				if (this.last) {
					return false;
				}
				int flag = this.input.read();
				if (flag < 0) {
					throw new EOFException("The encrypted archive is truncated");
				}
				if (flag > 1) {
					throw new IOException("The encrypted archive is damaged");
				}
				byte[] size = this.input.readNBytes(4);
				int length = size.length < 4 ? -1 : ByteBuffer.wrap(size).getInt();
				if (length < TAG || length > SEGMENT + TAG) {
					throw new IOException("The encrypted archive is damaged");
				}
				byte[] encrypted = this.input.readNBytes(length);
				if (encrypted.length < length) {
					throw new EOFException("The encrypted archive is truncated");
				}
				try {
					Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
					cipher.init(Cipher.DECRYPT_MODE, this.key, new GCMParameterSpec(TAG_BITS, nonce(this.prefix, this.segment, flag == 1)));
					cipher.updateAAD(this.header);
					this.plain = cipher.doFinal(encrypted);
				} catch (AEADBadTagException e) {
					throw new WrongPassphraseException();
				} catch (GeneralSecurityException e) {
					throw new IOException("Failed to decrypt the archive", e);
				}
				this.position = 0;
				this.segment++;
				this.last = flag == 1;
				if (this.last && this.input.read() >= 0) {
					throw new IOException("The encrypted archive has data after its last segment");
				}
			}
			return true;
		}

		@Override
		public int read() throws IOException {
			if (!this.fill()) {
				return -1;
			}
			return this.plain[this.position++] & 0xff;
		}

		@Override
		public int read(byte @NonNull [] buffer, int offset, int length) throws IOException {
			Objects.checkFromIndexSize(offset, length, buffer.length);
			if (length == 0) {
				return 0;
			}
			if (!this.fill()) {
				return -1;
			}
			int count = Math.min(length, this.plain.length - this.position);
			System.arraycopy(this.plain, this.position, buffer, offset, count);
			this.position += count;
			return count;
		}

		@Override
		public void close() throws IOException {
			this.input.close();
		}
	}
}
