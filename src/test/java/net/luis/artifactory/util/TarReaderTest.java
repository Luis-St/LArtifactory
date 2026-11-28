package net.luis.artifactory.util;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks the tar reader with the header formats of the archives of packages.<br>
 */
class TarReaderTest {
	
	private static byte[] header(String name, long size, char type, String prefix) {
		byte[] header = new byte[512];
		System.arraycopy(name.getBytes(StandardCharsets.US_ASCII), 0, header, 0, Math.min(100, name.length()));
		System.arraycopy(String.format("%011o\0", size).getBytes(StandardCharsets.US_ASCII), 0, header, 124, 12);
		header[156] = (byte) type;
		System.arraycopy("ustar".getBytes(StandardCharsets.US_ASCII), 0, header, 257, 5);
		System.arraycopy(prefix.getBytes(StandardCharsets.US_ASCII), 0, header, 345, prefix.length());
		return header;
	}
	
	private static void entry(ByteArrayOutputStream output, String name, char type, String prefix, byte[] content) {
		output.writeBytes(header(name, content.length, type, prefix));
		output.writeBytes(content);
		output.writeBytes(new byte[(512 - content.length % 512) % 512]);
	}
	
	@Test
	void readsEntriesWithPrefixesLongNamesAndPaxPaths() throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		entry(output, "./package/package.json", '0', "", "{}".getBytes(StandardCharsets.UTF_8));
		entry(output, "README.md", '0', "package/docs", "# Docs".getBytes(StandardCharsets.UTF_8));
		String longName = "package/" + "a".repeat(120) + ".txt";
		entry(output, "././@LongLink", 'L', "", (longName + "\0").getBytes(StandardCharsets.UTF_8));
		entry(output, "truncated", '0', "", "long".getBytes(StandardCharsets.UTF_8));
		String record = "path=package/pax.txt\n";
		String pax = (record.length() + 3) + " " + record;
		entry(output, "PaxHeader", 'x', "", pax.getBytes(StandardCharsets.UTF_8));
		entry(output, "ignored", '0', "", "pax".getBytes(StandardCharsets.UTF_8));
		entry(output, "package/dir/", '5', "", new byte[0]);
		output.writeBytes(new byte[1024]);
		
		try (TarReader tar = new TarReader(new ByteArrayInputStream(output.toByteArray()))) {
			TarReader.Entry first = tar.next();
			assertEquals("package/package.json", first.name());
			assertTrue(first.isFile());
			assertEquals("{}", new String(tar.content().readAllBytes(), StandardCharsets.UTF_8));
			// The content of an entry that is not read is skipped
			assertEquals("package/docs/README.md", tar.next().name());
			assertEquals(longName, tar.next().name());
			assertEquals("long", new String(tar.read(16), StandardCharsets.UTF_8));
			TarReader.Entry paxEntry = tar.next();
			assertEquals("package/pax.txt", paxEntry.name());
			assertNull(tar.read(2), "an entry larger than the limit");
			assertFalse(tar.next().isFile());
			assertNull(tar.next());
		}
	}
	
	@Test
	void readsBase256SizesAndRejectsTruncatedArchives() throws IOException {
		byte[] header = header("big.bin", 0, '0', "");
		Arrays.fill(header, 124, 136, (byte) 0);
		header[124] = (byte) 0x80;
		header[135] = 4;
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		output.writeBytes(header);
		output.writeBytes("data".getBytes(StandardCharsets.UTF_8));
		output.writeBytes(new byte[508 + 1024]);
		try (TarReader tar = new TarReader(new ByteArrayInputStream(output.toByteArray()))) {
			assertEquals(4, tar.next().size());
			assertEquals("data", new String(tar.content().readAllBytes(), StandardCharsets.UTF_8));
		}
		
		byte[] truncated = Arrays.copyOf(header("cut.bin", 2048, '0', ""), 1000);
		try (TarReader tar = new TarReader(new ByteArrayInputStream(truncated))) {
			tar.next();
			assertThrows(EOFException.class, () -> tar.content().readAllBytes());
		}
	}
}
