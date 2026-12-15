package net.luis.artifactory.settings;

import net.luis.artifactory.database.entity.InstanceSettingEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

import static net.luis.artifactory.database.Tables.*;

/**
 * The runtime settings of the instance, changed by administrators through {@code PATCH /api/settings}.<br>
 * Environment variables configure what is needed to start the server, these settings are feature toggles and parameters that can change
 * while it runs. A feature registers its {@link Setting settings} when it is created and reads them with {@link #get(Setting)}.<br>
 * The changed values are kept in memory, so reading a setting never queries the database.<br>
 */
public class SettingsService {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(SettingsService.class);
	private final SqlDatabase database;
	private final SettingRegistry registry = new SettingRegistry();
	private final Map<String, InstanceSettingEntity> stored = new ConcurrentHashMap<>();
	private final Map<String, List<Consumer<Object>>> listeners = new ConcurrentHashMap<>();
	
	public SettingsService(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}
	
	/**
	 * Loads the changed values, values of settings that are not registered (any more) are kept but ignored.<br>
	 */
	public void load() throws SqlException {
		this.stored.clear();
		for (InstanceSettingEntity entity : this.database.from(INSTANCE_SETTINGS).select().fetch()) {
			this.stored.put(entity.key(), entity);
		}
	}
	
	/**
	 * Loads the values again after the rows were replaced outside of this service, e.g. by the restore of a backup,
	 * and calls the listeners of every registered setting whose value changed, so a restored job schedule applies right away.<br>
	 */
	public void reload() throws SqlException {
		Map<String, Object> previous = new HashMap<>();
		for (Setting<?> setting : this.registry.all()) {
			previous.put(setting.key(), this.get(setting));
		}
		this.load();
		for (Setting<?> setting : this.registry.all()) {
			Object value = this.get(setting);
			if (!Objects.equals(previous.get(setting.key()), value)) {
				this.notify(setting.key(), value);
			}
		}
	}
	
	/**
	 * Registers a setting, its key must be unique.<br>
	 *
	 * @return The setting, so it can be registered where it is declared
	 */
	@NonNull
	public <T> Setting<T> register(@NonNull Setting<T> setting) {
		return this.registry.register(setting, () -> true);
	}
	
	@NonNull
	public List<Setting<?>> settings() {
		return this.registry.all();
	}
	
	/**
	 * The current value of a setting, its default value if it was not changed.<br>
	 */
	@Nullable
	public <T> T get(@NonNull Setting<T> setting) {
		InstanceSettingEntity entity = this.stored.get(setting.key());
		return setting.valueOf(entity == null ? null : entity.value());
	}
	
	/**
	 * The stored row of a changed setting, null if the setting has its default value.<br>
	 */
	@Nullable
	public InstanceSettingEntity stored(@NonNull Setting<?> setting) {
		return this.stored.get(setting.key());
	}
	
	/**
	 * Calls the listener with the new value whenever the setting is changed, e.g. to reschedule a job.<br>
	 */
	@SuppressWarnings("unchecked")
	public <T> void onChange(@NonNull Setting<T> setting, @NonNull Consumer<@Nullable T> listener) {
		Objects.requireNonNull(listener, "Listener must not be null");
		this.listeners.computeIfAbsent(setting.key(), _ -> new CopyOnWriteArrayList<>()).add(value -> listener.accept((T) value));
	}
	
	/**
	 * Changes several settings at once, all values are validated before anything is written.<br>
	 *
	 * @param changes The new values by key, a json null resets a setting to its default value
	 * @param actor The administrator that changed the settings
	 * @return The settings whose value changed
	 * @throws HttpError 400 if a key is unknown or a value does not fit its setting
	 */
	@NonNull
	public List<SettingChange> update(@NonNull Map<String, JsonNode> changes, @Nullable String actor) throws SqlException {
		Map<Setting<?>, Optional<String>> resolved = this.registry.resolve(changes);
		List<SettingChange> applied = new ArrayList<>();
		for (Map.Entry<Setting<?>, Optional<String>> entry : resolved.entrySet()) {
			InstanceSettingEntity current = this.stored.get(entry.getKey().key());
			String previous = current == null ? null : current.value();
			if (!Objects.equals(previous, entry.getValue().orElse(null))) {
				applied.add(new SettingChange(entry.getKey(), previous, entry.getValue().orElse(null)));
			}
		}
		this.write(applied, actor);
		return applied;
	}
	
	/**
	 * Changes one setting, for code that adjusts a setting itself.<br>
	 *
	 * @param value The new value, null resets the setting to its default value
	 */
	public <T> void set(@NonNull Setting<T> setting, @Nullable T value, @Nullable String actor) throws SqlException {
		if (this.registry.find(setting.key()) != setting) {
			throw new IllegalArgumentException("Setting " + setting.key() + " is not registered");
		}
		String stored = value == null || value.equals(setting.defaultValue()) ? null : setting.format(setting.type().validate(value));
		InstanceSettingEntity current = this.stored.get(setting.key());
		String previous = current == null ? null : current.value();
		if (!Objects.equals(previous, stored)) {
			this.write(List.of(new SettingChange(setting, previous, stored)), actor);
		}
	}
	
	private void write(@NonNull List<SettingChange> changes, @Nullable String actor) throws SqlException {
		if (changes.isEmpty()) {
			return;
		}
		Instant now = Instant.now();
		Map<String, InstanceSettingEntity> written = new LinkedHashMap<>();
		this.database.inTransaction(transaction -> {
			for (SettingChange change : changes) {
				String key = change.setting().key();
				transaction.from(INSTANCE_SETTINGS).delete().where(Sql.equalTo(SETTING_KEY, key)).execute();
				if (change.value() != null) {
					InstanceSettingEntity entity = new InstanceSettingEntity(key, change.value(), now, actor);
					transaction.from(INSTANCE_SETTINGS).insert(entity).execute();
					written.put(key, entity);
				}
			}
			return null;
		});
		for (SettingChange change : changes) {
			String key = change.setting().key();
			if (written.containsKey(key)) {
				this.stored.put(key, written.get(key));
			} else {
				this.stored.remove(key);
			}
			this.notify(key, this.get(change.setting()));
		}
	}
	
	private void notify(@NonNull String key, @Nullable Object value) {
		for (Consumer<Object> listener : this.listeners.getOrDefault(key, List.of())) {
			try {
				listener.accept(value);
			} catch (Exception e) {
				LOGGER.error("Listener of setting {} failed", key, e);
			}
		}
	}
}
