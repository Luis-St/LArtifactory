package net.luis.artifactory.settings;

import net.luis.artifactory.database.entity.RepositorySettingEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.SqlProvider;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

import static net.luis.artifactory.database.Tables.*;

/**
 * The settings of each repository, changed by administrators through {@code PATCH /api/repositories/{name}/settings}.<br>
 * A setting can depend on an instance setting, e.g. the per repository settings of a job are only {@linkplain #available() available}
 * while the job is enabled for the instance. A setting that is not available keeps its stored value, it applies again once it is available.<br>
 * A setting can also be limited to a {@linkplain RepositoryScope scope} of repositories, e.g. to local OCI repositories,
 * it is then neither listed nor accepted for the other repositories.<br>
 * The changed values of recently used repositories are kept in memory, so reading a setting of a repository (e.g. its storage quota on an upload)
 * queries the database once.<br>
 */
public class RepositorySettingsService {
	
	private static final int MAX_CACHE_ENTRIES = 10_000;
	private final SqlDatabase database;
	private final SettingRegistry registry = new SettingRegistry();
	private final Map<String, RepositoryScope> scopes = new ConcurrentHashMap<>();
	private final Map<String, Map<String, RepositorySettingEntity>> cache = Collections.synchronizedMap(new LinkedHashMap<String, Map<String, RepositorySettingEntity>>(256, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Map<String, RepositorySettingEntity>> eldest) {
			return this.size() > MAX_CACHE_ENTRIES;
		}
	});
	
	public RepositorySettingsService(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}
	
	@NonNull
	private static SqlCondition repositoryCondition(@NonNull String repository) {
		return Sql.equalTo(REPOSITORY_SETTING_REPOSITORY, repository);
	}
	
	/**
	 * Registers a setting that every repository has.<br>
	 */
	@NonNull
	public <T> Setting<T> register(@NonNull Setting<T> setting) {
		return this.registry.register(setting, () -> true);
	}
	
	/**
	 * Registers a setting that can only be changed while the condition holds, e.g. while the feature it configures is enabled for the instance.<br>
	 */
	@NonNull
	public <T> Setting<T> register(@NonNull Setting<T> setting, @NonNull BooleanSupplier available) {
		return this.register(setting, available, RepositoryScope.ALL);
	}
	
	/**
	 * Registers a setting that can only be changed while the condition holds and that only applies to the repositories of the scope.<br>
	 */
	@NonNull
	public <T> Setting<T> register(@NonNull Setting<T> setting, @NonNull BooleanSupplier available, @NonNull RepositoryScope scope) {
		Objects.requireNonNull(scope, "Scope must not be null");
		Setting<T> registered = this.registry.register(setting, available);
		this.scopes.put(setting.key(), scope);
		return registered;
	}
	
	@NonNull
	public List<Setting<?>> settings() {
		return this.registry.all();
	}
	
	/**
	 * The settings that can currently be changed, the api and the ui only show these.<br>
	 */
	@NonNull
	public List<Setting<?>> available() {
		return this.registry.available();
	}
	
	/**
	 * The settings that can currently be changed for a repository of the given type and class, the api and the ui only show these.<br>
	 */
	@NonNull
	public List<Setting<?>> available(@Nullable RepositoryType type, @NonNull RepositoryClass kind) {
		return this.registry.available().stream().filter(setting -> this.scope(setting).includes(type, kind)).toList();
	}
	
	public boolean isAvailable(@NonNull Setting<?> setting) {
		return this.registry.isAvailable(setting);
	}
	
	/**
	 * The repositories a setting applies to, every repository for a setting registered without a scope.<br>
	 */
	@NonNull
	public RepositoryScope scope(@NonNull Setting<?> setting) {
		return this.scopes.getOrDefault(setting.key(), RepositoryScope.ALL);
	}
	
	/**
	 * The current value of a setting of a repository, its default value if it was not changed.<br>
	 */
	@Nullable
	public <T> T get(@NonNull String repository, @NonNull Setting<T> setting) throws SqlException {
		RepositorySettingEntity entity = this.stored(repository).get(setting.key());
		return setting.valueOf(entity == null ? null : entity.value());
	}
	
	/**
	 * The stored rows of the changed settings of a repository by key.<br>
	 */
	@NonNull
	public Map<String, RepositorySettingEntity> stored(@NonNull String repository) throws SqlException {
		Map<String, RepositorySettingEntity> cached = this.cache.get(repository);
		if (cached != null) {
			return cached;
		}
		Map<String, RepositorySettingEntity> stored = new HashMap<>();
		for (RepositorySettingEntity entity : this.database.from(REPOSITORY_SETTINGS).select().where(repositoryCondition(repository)).fetch()) {
			stored.put(entity.key(), entity);
		}
		Map<String, RepositorySettingEntity> result = Collections.unmodifiableMap(stored);
		this.cache.put(repository, result);
		return result;
	}
	
	/**
	 * Changes several settings of a repository at once, all values are validated before anything is written.<br>
	 *
	 * @param type The type of the repository, null for an unknown type
	 * @param kind The class of the repository
	 * @param changes The new values by key, a json null resets a setting to its default value
	 * @param actor The administrator that changed the settings
	 * @return The settings whose value changed
	 * @throws HttpError 400 if a key is unknown, the setting is not available, does not apply to the repository or a value does not fit its setting
	 */
	@NonNull
	public List<SettingChange> update(@NonNull String repository, @Nullable RepositoryType type, @NonNull RepositoryClass kind, @NonNull Map<String, JsonNode> changes, @Nullable String actor) throws SqlException {
		Map<Setting<?>, Optional<String>> resolved = this.registry.resolve(changes);
		for (Setting<?> setting : resolved.keySet()) {
			RepositoryScope scope = this.scope(setting);
			if (!scope.includes(type, kind)) {
				throw HttpError.badRequest("Setting " + setting.key() + " does not apply to repository " + repository + ", only to " + scope.describe());
			}
		}
		Map<String, RepositorySettingEntity> stored = this.stored(repository);
		List<SettingChange> applied = new ArrayList<>();
		for (Map.Entry<Setting<?>, Optional<String>> entry : resolved.entrySet()) {
			RepositorySettingEntity current = stored.get(entry.getKey().key());
			String previous = current == null ? null : current.value();
			if (!Objects.equals(previous, entry.getValue().orElse(null))) {
				applied.add(new SettingChange(entry.getKey(), previous, entry.getValue().orElse(null)));
			}
		}
		if (applied.isEmpty()) {
			return applied;
		}
		Instant now = Instant.now();
		try {
			this.database.inTransaction(transaction -> {
				for (SettingChange change : applied) {
					transaction.from(REPOSITORY_SETTINGS).delete().where(SqlCondition.allOf(repositoryCondition(repository), Sql.equalTo(REPOSITORY_SETTING_KEY, change.setting().key()))).execute();
					if (change.value() != null) {
						transaction.from(REPOSITORY_SETTINGS).insert(new RepositorySettingEntity(repository, change.setting().key(), change.value(), now, actor)).execute();
					}
				}
				return null;
			});
		} finally {
			this.cache.remove(repository);
		}
		return applied;
	}
	
	/**
	 * Deletes all settings of a repository, in the transaction that deletes the repository.<br>
	 * The cached values are dropped with {@link #evict(String)} once the transaction was committed.<br>
	 */
	public void delete(@NonNull SqlProvider sql, @NonNull String repository) throws SqlException {
		sql.from(REPOSITORY_SETTINGS).delete().where(repositoryCondition(repository)).execute();
	}
	
	public void evict(@NonNull String repository) {
		this.cache.remove(repository);
	}
}
