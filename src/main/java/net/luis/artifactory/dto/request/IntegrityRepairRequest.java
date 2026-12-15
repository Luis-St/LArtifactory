package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * Repairs a file the integrity check reported.<br>
 *
 * @param path The path of the file
 * @param action {@code verify} reads the file again, {@code refetch} fetches a cached file of a remote repository from the upstream again, {@code delete} deletes the file
 */
public record IntegrityRepairRequest(@Nullable String path, @Nullable String action) {}
