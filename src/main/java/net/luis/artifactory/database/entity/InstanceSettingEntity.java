package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A changed instance setting, a setting without a row has its default value.<br>
 *
 * @param key The key of the setting, e.g. {@code downloads.statistics}
 * @param value The value in its stored text form
 * @param updatedAt When the value was last changed
 * @param updatedBy The administrator that changed it, null if unknown
 */
public record InstanceSettingEntity(
	@NonNull String key,
	@NonNull String value,
	@NonNull Instant updatedAt,
	@Nullable String updatedBy
) {}
