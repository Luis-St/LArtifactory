package net.luis.artifactory.backup;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the encryption of backup archives in segments of AES-GCM.<br>
 */
class BackupCipherTest {
	
	private static final String PASSPHRASE = "correct horse battery staple";
	/**
	 * The fewest iterations an archive may have, enough for the tests and faster than the iterations of new archives.<br>
	 */
	private static final int ITERATIONS = 100_000;
	
	private static byte[] encrypt(byte[] plain) throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (OutputStream encrypted = BackupCipher.encrypt(output, PASSPHRASE, ITERATIONS)) {
			// Written in uneven pieces, so segments are filled across writes
			for (int offset = 0; offset < plain.length; offset += 777_777) {
				encrypted.write(plain, offset, Math.min(777_777, plain.length - offset));
			}
		}
		return output.toByteArray();
	}
	
	private static byte[] decrypt(byte[] encrypted, String passphrase) throws IOException {
		try (InputStream input = BackupCipher.decrypt(new ByteArrayInputStream(encrypted), passphrase)) {
			return input.readAllBytes();
		}
	}
	
	@Test
	void roundTripsContentOfEverySize() throws IOException {
		Random random = new Random(42);
		for (int size : new int[] { 0, 1, BackupCipher.SEGMENT - 1, BackupCipher.SEGMENT, BackupCipher.SEGMENT + 1, 3 * BackupCipher.SEGMENT + 17 }) {
			byte[] plain = new byte[size];
			random.nextBytes(plain);
			byte[] encrypted = encrypt(plain);
			assertTrue(BackupCipher.isEncrypted(encrypted));
			assertArrayEquals(plain, decrypt(encrypted, PASSPHRASE), "size " + size);
		}
	}
	
	@Test
	void rejectsAWrongPassphraseRightAway() throws IOException {
		byte[] encrypted = encrypt("secret".getBytes(StandardCharsets.UTF_8));
		assertThrows(BackupCipher.WrongPassphraseException.class, () -> BackupCipher.decrypt(new ByteArrayInputStream(encrypted), "another passphrase"));
	}
	
	@Test
	void rejectsChangedAndTruncatedArchives() throws IOException {
		byte[] plain = new byte[2 * BackupCipher.SEGMENT + 10];
		byte[] encrypted = encrypt(plain);
		byte[] changed = encrypted.clone();
		changed[changed.length - 20] ^= 1;
		assertThrows(IOException.class, () -> decrypt(changed, PASSPHRASE));
		// Two whole segments without the last one look like a shorter archive, the missing last flag reveals it
		byte[] truncated = Arrays.copyOf(encrypted, encrypted.length - (10 + 16 + 5));
		assertThrows(EOFException.class, () -> decrypt(truncated, PASSPHRASE));
		byte[] header = encrypted.clone();
		header[20] ^= 1;
		assertThrows(IOException.class, () -> decrypt(header, PASSPHRASE), "the header is authenticated by every segment");
		byte[] appended = Arrays.copyOf(encrypted, encrypted.length + 1);
		assertThrows(IOException.class, () -> decrypt(appended, PASSPHRASE));
	}
	
	@Test
	void plainArchivesAreNotEncrypted() {
		assertFalse(BackupCipher.isEncrypted("manifest.json".getBytes(StandardCharsets.US_ASCII)));
		assertFalse(BackupCipher.isEncrypted(new byte[0]));
		assertThrows(IOException.class, () -> BackupCipher.decrypt(new ByteArrayInputStream(new byte[512]), PASSPHRASE));
	}
}
