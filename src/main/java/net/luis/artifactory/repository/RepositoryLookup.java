package net.luis.artifactory.repository;

import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

import static net.luis.artifactory.database.Tables.*;

/**
 * Finds repositories by their id, by their type and name and by the references people write, {@code type/name}.<br>
 * A class of its own, because the audit log and the webhooks translate ids to names as well and exist before the {@link RepositoryService}.<br>
 */
public class RepositoryLookup {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(RepositoryLookup.class);
	private static final int MAX_CACHE_ENTRIES = 10_000;
	private final SqlDatabase database;
	// Bounded LRU cache: repository lookups use request supplied names (including misses), an unbounded cache would
	// let an attacker exhaust memory by requesting endless distinct repository names. An id has no slash, a reference always has one
	private final Map<String, Optional<RepositoryEntity>> cache = Collections.synchronizedMap(new LinkedHashMap<String, Optional<RepositoryEntity>>(256, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Optional<RepositoryEntity>> eldest) {
			return this.size() > MAX_CACHE_ENTRIES;
		}
	});
	
	public RepositoryLookup(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}
	
	@Nullable
	private RepositoryEntity cached(@NonNull String key, @NonNull SqlCondition condition) throws SqlException {
		Optional<RepositoryEntity> cached = this.cache.get(key);
		if (cached != null) {
			return cached.orElse(null);
		}
		RepositoryEntity repository = this.database.from(REPOSITORIES).select().where(condition).fetchOneOrNull();
		this.cache.put(key, Optional.ofNullable(repository));
		return repository;
	}
	
	@Nullable
	public RepositoryEntity byId(@NonNull String id) throws SqlException {
		return this.cached(id, Sql.equalTo(REPOSITORY_ID, id));
	}
	
	@Nullable
	public RepositoryEntity find(@NonNull String type, @NonNull String name) throws SqlException {
		return this.cached(RepositoryEntity.reference(type, name), SqlCondition.allOf(Sql.equalTo(REPOSITORY_TYPE, type), Sql.equalTo(REPOSITORY_NAME, name)));
	}
	
	@NonNull
	private List<RepositoryEntity> named(@NonNull String name) throws SqlException {
		return this.database.from(REPOSITORIES).select().where(Sql.equalTo(REPOSITORY_NAME, name)).orderBy(REPOSITORY_CREATED_AT.ascending(), REPOSITORY_ID.ascending()).fetch();
	}
	
	/**
	 * Finds the repository a reference names, {@code type/name}, or only the name if no repository of another type has it as well.<br>
	 *
	 * @return The repository, null if there is none
	 * @throws HttpError 400 if several repositories have the name
	 */
	@Nullable
	public RepositoryEntity resolve(@NonNull String reference) throws SqlException {
		int slash = reference.indexOf('/');
		if (slash >= 0) {
			return this.find(reference.substring(0, slash), reference.substring(slash + 1));
		}
		List<RepositoryEntity> named = this.named(reference);
		if (named.size() > 1) {
			throw HttpError.badRequest("Several repositories are named " + reference + ", use one of " + String.join(", ", named.stream().map(RepositoryEntity::reference).toList()));
		}
		return named.isEmpty() ? null : named.getFirst();
	}
	
	/**
	 * Finds the repository a host is mapped to. A name without a type is the oldest repository with it, so a mapping keeps its repository
	 * when a repository of another type gets the same name.<br>
	 */
	@Nullable
	public RepositoryEntity mapped(@NonNull String reference) throws SqlException {
		if (reference.indexOf('/') >= 0) {
			return this.resolve(reference);
		}
		// The prefix can not be a type, so the entry never collides with the one of a reference
		Optional<RepositoryEntity> cached = this.cache.get("/" + reference);
		if (cached == null) {
			cached = this.named(reference).stream().findFirst();
			this.cache.put("/" + reference, cached);
		}
		return cached.orElse(null);
	}
	
	/**
	 * The reference of the repository with the id to show it to people, a value that is no id of a repository is returned as it is.<br>
	 * Never throws, it is used for log messages, the audit log and webhooks.<br>
	 */
	@NonNull
	public String reference(@NonNull String id) {
		if (id.indexOf('/') >= 0 || "*".equals(id)) {
			return id;
		}
		try {
			RepositoryEntity repository = this.byId(id);
			return repository == null ? id : repository.reference();
		} catch (SqlException e) {
			LOGGER.warn("Failed to look up the repository {}", id, e);
			return id;
		}
	}
	
	/**
	 * Drops the cached repositories, after one was created, changed or deleted.<br>
	 */
	public void evict() {
		this.cache.clear();
	}
}
