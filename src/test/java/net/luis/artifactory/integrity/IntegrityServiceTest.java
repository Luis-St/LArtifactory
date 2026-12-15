package net.luis.artifactory.integrity;

import net.luis.artifactory.database.entity.FileEntity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class IntegrityServiceTest {
	
	private static final String SHA256 = "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824";
	
	@TempDir
	Path directory;
	
	private static FileEntity file(long size) {
		return new FileEntity("repo", "hello.txt", null, null, size, SHA256, "b".repeat(40), "c".repeat(32), "d".repeat(128), "text/plain", null, Instant.EPOCH, null);
	}
	
	@Test
	void classifiesTheProblemOfAFile() {
		assertNull(IntegrityService.kindOf(file(5), "ok", 5L, SHA256));
		assertEquals(IntegrityService.MISSING, IntegrityService.kindOf(file(5), IntegrityService.MISSING, null, null));
		assertEquals(IntegrityService.UNREADABLE, IntegrityService.kindOf(file(5), IntegrityService.UNREADABLE, 5L, null));
		assertEquals(IntegrityService.SIZE, IntegrityService.kindOf(file(5), "corrupt", 4L, null), "a blob of another size is not read");
		assertEquals(IntegrityService.DIGEST, IntegrityService.kindOf(file(5), "corrupt", 5L, "f".repeat(64)));
		assertEquals(IntegrityService.SIZE, IntegrityService.kindOf(file(6), "ok", 5L, SHA256), "a record with a wrong size");
	}
	
	@Test
	void hashesBlobsAndStopsWhenCancelled() throws Exception {
		Path blob = this.directory.resolve("blob");
		Files.write(blob, "hello".getBytes(StandardCharsets.UTF_8));
		assertEquals(SHA256, IntegrityService.hash(blob, new Throttle(0), () -> false));
		assertThrows(InterruptedException.class, () -> IntegrityService.hash(blob, new Throttle(0), () -> true));
	}
}
