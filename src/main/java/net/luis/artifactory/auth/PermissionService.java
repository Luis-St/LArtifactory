package net.luis.artifactory.auth;

import net.luis.artifactory.database.entity.GrantEntity;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

import static net.luis.artifactory.database.Tables.*;

/**
 * Stores the access levels granted to users and groups per repository, optionally restricted to a {@link AccessPattern pattern}.<br>
 * A grant is identified by its repository, subject and pattern, granting again replaces its level.<br>
 */
public class PermissionService {
	
	private final SqlDatabase database;
	
	public PermissionService(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}
	
	@NonNull
	private static SqlCondition keyCondition(@NonNull String repository, @NonNull String subjectType, @NonNull String subject, @NonNull String pattern) {
		return SqlCondition.allOf(Sql.equalTo(GRANT_REPOSITORY, repository), Sql.equalTo(GRANT_SUBJECT_TYPE, subjectType), Sql.equalTo(GRANT_SUBJECT, subject), Sql.equalTo(GRANT_PATTERN, pattern));
	}
	
	/**
	 * Lists the grants, each filter is optional.<br>
	 */
	@NonNull
	public List<GrantEntity> list(@Nullable String repository, @Nullable String subjectType, @Nullable String subject) throws SqlException {
		List<SqlCondition> conditions = new ArrayList<>();
		if (repository != null) {
			conditions.add(Sql.equalTo(GRANT_REPOSITORY, repository));
		}
		if (subjectType != null) {
			conditions.add(Sql.equalTo(GRANT_SUBJECT_TYPE, subjectType));
		}
		if (subject != null) {
			conditions.add(Sql.equalTo(GRANT_SUBJECT, subject));
		}
		var query = this.database.from(GRANTS).select();
		if (!conditions.isEmpty()) {
			query = query.where(SqlCondition.allOf(conditions));
		}
		return query.orderBy(GRANT_REPOSITORY.ascending(), GRANT_SUBJECT_TYPE.ascending(), GRANT_SUBJECT.ascending(), GRANT_PATTERN.ascending()).fetch();
	}
	
	@Nullable
	public GrantEntity get(@NonNull String repository, @NonNull String subjectType, @NonNull String subject, @NonNull String pattern) throws SqlException {
		return this.database.from(GRANTS).select().where(keyCondition(repository, subjectType, subject, pattern)).fetchOneOrNull();
	}
	
	/**
	 * Grants the level, replacing the level of an existing grant with the same key.<br>
	 */
	public void set(@NonNull String repository, @NonNull String subjectType, @NonNull String subject, @NonNull String pattern, @NonNull AccessLevel level) throws SqlException {
		this.database.inTransaction(transaction -> {
			transaction.from(GRANTS).delete().where(keyCondition(repository, subjectType, subject, pattern)).execute();
			return transaction.from(GRANTS).insert(new GrantEntity(repository, subjectType, subject, pattern, level.name())).execute();
		});
	}
	
	public int remove(@NonNull String repository, @NonNull String subjectType, @NonNull String subject, @NonNull String pattern) throws SqlException {
		return this.database.from(GRANTS).delete().where(keyCondition(repository, subjectType, subject, pattern)).execute();
	}
	
	/**
	 * Returns the grants that apply to a user, its own and those of its groups, on all repositories.<br>
	 */
	@NonNull
	public List<GrantEntity> grantsOf(@NonNull String username) throws SqlException {
		List<String> groups = this.database.from(GROUP_MEMBERS).select(MEMBER_GROUP).where(Sql.equalTo(MEMBER_USERNAME, username)).fetch();
		SqlCondition condition = SqlCondition.allOf(Sql.equalTo(GRANT_SUBJECT_TYPE, GrantEntity.USER), Sql.equalTo(GRANT_SUBJECT, username));
		if (!groups.isEmpty()) {
			condition = SqlCondition.anyOf(condition, SqlCondition.allOf(Sql.equalTo(GRANT_SUBJECT_TYPE, GrantEntity.GROUP), Sql.in(GRANT_SUBJECT, groups.toArray(String[]::new))));
		}
		return this.database.from(GRANTS).select().where(condition).fetch();
	}
}
