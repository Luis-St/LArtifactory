package net.luis.artifactory.settings;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * A typed key of a runtime setting with its default value, stored by the {@link SettingsService} for the instance
 * or by the {@link RepositorySettingsService} per repository.<br>
 * A feature declares its settings as constants and registers them when it is created, values are changed by administrators through the api.<br>
 *
 * @param key The unique key, lowercase words separated by dots or dashes, e.g. {@code downloads.statistics}
 * @param type The type of the value
 * @param defaultValue The value while the setting was not changed, null if the setting is unset by default (e.g. no storage quota)
 * @param group The heading the ui shows the setting under
 * @param label The short name shown by the ui
 * @param description What the setting does
 * @param <T> The java type of the value
 */
public record Setting<T>(
	@NonNull String key,
	@NonNull SettingType<T> type,
	@Nullable T defaultValue,
	@NonNull String group,
	@NonNull String label,
	@NonNull String description
) {
	
	public static final Pattern KEY_PATTERN = Pattern.compile("[a-z0-9]+([.-][a-z0-9]+)*");
	public static final int MAX_KEY_LENGTH = 128;
	
	public Setting {
		Objects.requireNonNull(key, "Key must not be null");
		Objects.requireNonNull(type, "Type must not be null");
		Objects.requireNonNull(group, "Group must not be null");
		Objects.requireNonNull(label, "Label must not be null");
		Objects.requireNonNull(description, "Description must not be null");
		if (key.length() > MAX_KEY_LENGTH || !KEY_PATTERN.matcher(key).matches()) {
			throw new IllegalArgumentException("Invalid setting key '" + key + "', allowed: " + KEY_PATTERN.pattern());
		}
		if (defaultValue != null) {
			type.validate(defaultValue);
		}
	}
	
	@NonNull
	public static Setting<Boolean> flag(@NonNull String key, @NonNull String group, @NonNull String label, @NonNull String description, boolean defaultValue) {
		return new Setting<>(key, new SettingType.Flag(), defaultValue, group, label, description);
	}
	
	/**
	 * @param unit The unit shown by the ui, e.g. {@code bytes}, {@code minutes} or empty for a plain number
	 */
	@NonNull
	public static Setting<Long> number(@NonNull String key, @NonNull String group, @NonNull String label, @NonNull String description, @Nullable Long defaultValue, long min, long max, @NonNull String unit) {
		return new Setting<>(key, new SettingType.Number(min, max, unit), defaultValue, group, label, description);
	}
	
	@NonNull
	public static Setting<String> choice(@NonNull String key, @NonNull String group, @NonNull String label, @NonNull String description, @NonNull String defaultValue, @NonNull List<String> choices) {
		return new Setting<>(key, new SettingType.Choice(choices), defaultValue, group, label, description);
	}
	
	@NonNull
	public static Setting<String> text(@NonNull String key, @NonNull String group, @NonNull String label, @NonNull String description, @Nullable String defaultValue, int maxLength) {
		return new Setting<>(key, new SettingType.Text(maxLength), defaultValue, group, label, description);
	}
	
	/**
	 * A text that is validated further, e.g. a list of patterns.<br>
	 *
	 * @param check Returns the valid text or throws an {@link IllegalArgumentException} whose message completes the sentence {@code "Invalid value of key, it ..."}
	 */
	@NonNull
	public static Setting<String> text(@NonNull String key, @NonNull String group, @NonNull String label, @NonNull String description, @Nullable String defaultValue, int maxLength,
									   @NonNull UnaryOperator<String> check) {
		return new Setting<>(key, new SettingType.Text(maxLength, check), defaultValue, group, label, description);
	}
	
	/**
	 * Returns the stored value, or the default if nothing is stored or the stored value does not fit the type any more.<br>
	 */
	@Nullable
	public T valueOf(@Nullable String stored) {
		if (stored == null) {
			return this.defaultValue;
		}
		try {
			return this.type.parse(stored);
		} catch (IllegalArgumentException e) {
			return this.defaultValue;
		}
	}
	
	/**
	 * Converts a value to its stored text form.<br>
	 */
	@NonNull
	public String format(@NonNull T value) {
		return this.type.format(value);
	}
}
