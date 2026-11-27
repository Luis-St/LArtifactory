package net.luis.artifactory.dto.response;

import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingType;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;

/**
 * A setting with its current value and what the ui needs to edit it.<br>
 *
 * @param type {@code boolean}, {@code number}, {@code choice} or {@code text}
 * @param unit The unit of a number, e.g. {@code bytes} or {@code minutes}, empty for a plain number
 * @param defaultValue The value while the setting was not changed, null if it is unset by default
 * @param value The current value, null if the setting is unset
 * @param changed Whether the value was changed from the default
 */
public record SettingResponse(
	@NonNull String key,
	@NonNull String group,
	@NonNull String label,
	@NonNull String description,
	@NonNull String type,
	@Nullable String unit,
	@Nullable Long min,
	@Nullable Long max,
	@Nullable List<String> choices,
	@Nullable Integer maxLength,
	@Nullable Object defaultValue,
	@Nullable Object value,
	boolean changed,
	@Nullable Instant updatedAt,
	@Nullable String updatedBy
) {
	
	/**
	 * @param stored The stored value, null if the setting has its default value
	 */
	@NonNull
	public static SettingResponse of(@NonNull Setting<?> setting, @Nullable String stored, @Nullable Instant updatedAt, @Nullable String updatedBy) {
		String unit = null;
		Long min = null;
		Long max = null;
		List<String> choices = null;
		Integer maxLength = null;
		switch (setting.type()) {
			case SettingType.Number number -> {
				unit = number.unit();
				min = number.min();
				max = number.max();
			}
			case SettingType.Choice choice -> choices = choice.choices();
			case SettingType.Text text -> maxLength = text.maxLength();
			case SettingType.Flag _ -> {}
		}
		return new SettingResponse(setting.key(), setting.group(), setting.label(), setting.description(), setting.type().id(), unit, min, max, choices, maxLength,
			setting.defaultValue(), setting.valueOf(stored), stored != null, stored == null ? null : updatedAt, stored == null ? null : updatedBy);
	}
}
