package net.luis.artifactory.util;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks that the tar writer writes archives the tar reader reads back.<br>
 */
class TarWriterTest {
	
	@Test
	void writesEntriesTheReaderReadsBack() throws IOException {
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (TarWriter tar = new TarWriter(output)) {
			tar.file("manifest.json", "{}".getBytes(StandardCharsets.UTF_8), 1_700_000_000L);
			tar.file("empty", new byte[0], 0);
			tar.file("data/a.jsonl", 600, 0, new ByteArrayInputStream(new byte[600]));
		}
		assertEquals(0, output.size() % 512, "an archive consists of whole blocks");
		try (TarReader reader = new TarReader(new ByteArrayInputStream(output.toByteArray()))) {
			TarReader.Entry manifest = reader.next();
			assertEquals("manifest.json", manifest.name());
			assertTrue(manifest.isFile());
			assertEquals("{}", new String(reader.content().readAllBytes(), StandardCharsets.UTF_8));
			assertEquals(0, reader.next().size());
			TarReader.Entry data = reader.next();
			assertEquals("data/a.jsonl", data.name());
			assertEquals(600, reader.content().readAllBytes().length);
			assertNull(reader.next());
		}
	}
	
	@Test
	void headersHaveAValidChecksumAndLargeSizesInBase256() {
		byte[] header = TarWriter.header("blob", 9L * 1024 * 1024 * 1024, 0);
		long checksum = 0;
		for (int i = 0; i < 512; i++) {
			checksum += i >= 148 && i < 156 ? ' ' : header[i] & 0xff;
		}
		assertEquals(checksum, Long.parseLong(new String(header, 148, 6, StandardCharsets.US_ASCII), 8));
		assertEquals((byte) 0x80, header[124], "a size beyond 8 GiB is written in base-256");
		assertEquals("ustar", new String(header, 257, 5, StandardCharsets.US_ASCII));
	}
	
	@Test
	void rejectsLongNamesAndContentOfAnotherSize() {
		TarWriter tar = new TarWriter(new ByteArrayOutputStream());
		assertThrows(IllegalArgumentException.class, () -> tar.file("a".repeat(101), new byte[0], 0));
		assertThrows(IllegalArgumentException.class, () -> tar.file("", new byte[0], 0));
		assertThrows(EOFException.class, () -> tar.file("short", 10, 0, new ByteArrayInputStream(new byte[5])));
		assertThrows(IOException.class, () -> new TarWriter(new ByteArrayOutputStream()).file("long", 1, 0, new ByteArrayInputStream(new byte[5])));
	}
	
	@Test
	void finishedArchivesTakeNoFurtherEntries() throws IOException {
		TarWriter tar = new TarWriter(new ByteArrayOutputStream());
		tar.finish();
		assertThrows(IllegalStateException.class, () -> tar.file("late", new byte[0], 0));
	}
}
