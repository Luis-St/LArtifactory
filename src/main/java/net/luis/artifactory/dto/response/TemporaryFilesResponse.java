package net.luis.artifactory.dto.response;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * The content of the temporary directory.<br>
 *
 * @param path The temporary directory, {@code ARTIFACTORY_TEMP_PATH}
 * @param files The number of files
 * @param bytes The size of the files
 * @param oldest When the least recently modified file was modified, null if there is none
 * @param retained The files of open OCI upload sessions, never cleared
 * @param clearMinAgeMinutes The default and lowest minimum age of cleared files, the setting {@code storage.temp.clear-min-age}
 */
public record TemporaryFilesResponse(@NonNull String path, long files, long bytes, @Nullable Instant oldest, int retained, long clearMinAgeMinutes) {}
