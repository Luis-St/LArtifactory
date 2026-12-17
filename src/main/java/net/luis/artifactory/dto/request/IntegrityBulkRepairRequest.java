package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * Repairs every listed file the integrity check reported with the same action.<br>
 *
 * @param action {@code verify} reads the files again, {@code refetch} fetches the cached files of remote repositories from the upstream again
 */
public record IntegrityBulkRepairRequest(@Nullable String action) {}
