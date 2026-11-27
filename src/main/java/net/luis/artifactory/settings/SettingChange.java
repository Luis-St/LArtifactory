package net.luis.artifactory.settings;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * A changed value of a setting, both values in their stored text form.<br>
 *
 * @param setting The changed setting
 * @param previous The value before the change, null if the setting had its default value
 * @param value The new value, null if the setting was reset to its default value
 */
public record SettingChange(@NonNull Setting<?> setting, @Nullable String previous, @Nullable String value) {
	
	public SettingChange {
		Objects.requireNonNull(setting, "Setting must not be null");
	}
	
	/**
	 * Describes the changes for the audit log, e.g. {@code downloads.statistics: default -> false}.<br>
	 */
	@NonNull
	public static String describe(@NonNull List<SettingChange> changes) {
		return changes.stream().map(change -> change.setting().key() + ": " + Objects.requireNonNullElse(change.previous(), "default") + " -> " + Objects.requireNonNullElse(change.value(), "default"))
			.collect(Collectors.joining(", "));
	}
	
	/**
	 * The keys of the changed settings, the target of the audit entry.<br>
	 */
	@NonNull
	public static String keys(@NonNull List<SettingChange> changes) {
		return changes.stream().map(change -> change.setting().key()).collect(Collectors.joining(","));
	}
}
