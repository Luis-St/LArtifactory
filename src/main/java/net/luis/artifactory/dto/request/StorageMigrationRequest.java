package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * A migration of all blobs of one storage location to another one.<br>
 * The source copies are always deleted after the orphan grace period, backups of a location are made with external tools.<br>
 *
 * @param source The id of the location the blobs are moved from
 * @param target The id of the location the blobs are moved to, it must be active
 * @param verify Whether every copy is read back and compared with its digest, true if omitted
 */
public record StorageMigrationRequest(@Nullable String source, @Nullable String target, @Nullable Boolean verify) {}
