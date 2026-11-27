package net.luis.artifactory.settings;

import net.luis.artifactory.http.HttpError;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * The registered settings of one scope in registration order, shared by the {@link SettingsService} and the {@link RepositorySettingsService}.<br>
 */
final class SettingRegistry {
	
	private final Map<String, Entry> settings = new LinkedHashMap<>();
	
	SettingRegistry() {}
	
	@Nullable
	private static <T> String stored(@NonNull Setting<T> setting, @Nullable JsonNode node) {
		if (node == null || node.isNull() || node.isMissingNode()) {
			return null;
		}
		T value;
		try {
			value = setting.type().read(node);
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest("Invalid value of " + setting.key() + ", it " + e.getMessage());
		}
		// A value equal to the default is stored as the default, so a later change of the default applies to it
		return value.equals(setting.defaultValue()) ? null : setting.format(value);
	}
	
	synchronized <T> @NonNull Setting<T> register(@NonNull Setting<T> setting, @NonNull BooleanSupplier available) {
		Objects.requireNonNull(setting, "Setting must not be null");
		Objects.requireNonNull(available, "Availability must not be null");
		if (this.settings.containsKey(setting.key())) {
			throw new IllegalStateException("Setting " + setting.key() + " is already registered");
		}
		this.settings.put(setting.key(), new Entry(setting, available));
		return setting;
	}
	
	@Nullable
	synchronized Setting<?> find(@NonNull String key) {
		Entry entry = this.settings.get(key);
		return entry == null ? null : entry.setting();
	}
	
	synchronized @NonNull List<Setting<?>> all() {
		return this.settings.values().stream().<Setting<?>>map(Entry::setting).toList();
	}
	
	synchronized @NonNull List<Setting<?>> available() {
		return this.settings.values().stream().filter(entry -> entry.available().getAsBoolean()).<Setting<?>>map(Entry::setting).toList();
	}
	
	synchronized boolean isAvailable(@NonNull Setting<?> setting) {
		Entry entry = this.settings.get(setting.key());
		return entry != null && entry.setting() == setting && entry.available().getAsBoolean();
	}
	
	/**
	 * Validates the requested values of a change request before anything is written.<br>
	 *
	 * @param changes The new values by key, a json null resets a setting to its default value
	 * @return The new stored values by setting, null for the default value
	 * @throws HttpError 400 if a key is unknown, the setting is not available or a value does not fit its setting
	 */
	@NonNull
	Map<Setting<?>, Optional<String>> resolve(@NonNull Map<String, JsonNode> changes) {
		Map<Setting<?>, Optional<String>> resolved = new LinkedHashMap<>();
		for (Map.Entry<String, JsonNode> change : changes.entrySet()) {
			Setting<?> setting = this.find(change.getKey());
			if (setting == null) {
				throw HttpError.badRequest("Unknown setting: " + change.getKey());
			}
			if (!this.isAvailable(setting)) {
				throw HttpError.badRequest("Setting " + change.getKey() + " is not available, enable the feature it belongs to first");
			}
			resolved.put(setting, Optional.ofNullable(stored(setting, change.getValue())));
		}
		return resolved;
	}
	
	private record Entry(@NonNull Setting<?> setting, @NonNull BooleanSupplier available) {}
}
