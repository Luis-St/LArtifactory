package net.luis.artifactory.dto.response;

import net.luis.artifactory.storage.StorageService;
import org.jspecify.annotations.NonNull;

import java.time.Instant;

/**
 * The result of a test of a storage location, a probe file was written, read back and deleted.<br>
 */
public record StorageTestResponse(boolean success, @NonNull String message, @NonNull Instant testedAt, long durationMillis) {
	
	@NonNull
	public static StorageTestResponse of(StorageService.@NonNull TestResult result) {
		return new StorageTestResponse(result.success(), result.message(), result.testedAt(), result.durationMillis());
	}
}
