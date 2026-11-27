package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A changed setting of one repository, a setting without a row has its default value.<br>
 *
 * @param repository The name of the repository
 * @param key The key of the setting, e.g. {@code storage.max-size}
 * @param value The value in its stored text form
 * @param updatedAt When the value was last changed
 * @param updatedBy The administrator that changed it, null if unknown
 */
public record RepositorySettingEntity(
	@NonNull String repository,
	@NonNull String key,
	@NonNull String value,
	@NonNull Instant updatedAt,
	@Nullable String updatedBy
) {}
