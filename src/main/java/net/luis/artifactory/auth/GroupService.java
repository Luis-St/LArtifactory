package net.luis.artifactory.auth;

import net.luis.artifactory.database.entity.GrantEntity;
import net.luis.artifactory.database.entity.GroupEntity;
import net.luis.artifactory.database.entity.GroupMemberEntity;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.*;

import static net.luis.artifactory.database.Tables.*;

/**
 * Stores groups of users and their members, the permissions of a group are {@linkplain PermissionService grants} with the subject type {@code group}.<br>
 */
public class GroupService {
	
	private final SqlDatabase database;
	
	public GroupService(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}
	
	@NonNull
	private static SqlCondition memberCondition(@NonNull String group, @NonNull String username) {
		return SqlCondition.allOf(Sql.equalTo(MEMBER_GROUP, group), Sql.equalTo(MEMBER_USERNAME, username));
	}
	
	@NonNull
	private static SqlCondition grantCondition(@NonNull String group) {
		return SqlCondition.allOf(Sql.equalTo(GRANT_SUBJECT_TYPE, GrantEntity.GROUP), Sql.equalTo(GRANT_SUBJECT, group));
	}
	
	@NonNull
	public List<GroupEntity> list() throws SqlException {
		return this.database.from(GROUPS).select().orderBy(GROUP_NAME.ascending()).fetch();
	}
	
	@Nullable
	public GroupEntity get(@NonNull String name) throws SqlException {
		return this.database.from(GROUPS).select().where(Sql.equalTo(GROUP_NAME, name)).fetchOneOrNull();
	}
	
	/**
	 * Returns whether another group exists whose name differs from the given one only by case.<br>
	 *
	 * @param except The group that is renamed, it does not count, null for a new group
	 */
	public boolean existsIgnoreCase(@NonNull String name, @Nullable String except) throws SqlException {
		SqlCondition condition = Sql.equalTo(Sql.lower(GROUP_NAME), name.toLowerCase(Locale.ROOT));
		if (except != null) {
			condition = SqlCondition.allOf(condition, Sql.equalTo(GROUP_NAME, except).not());
		}
		return this.database.from(GROUPS).select().where(condition).exists();
	}
	
	@NonNull
	public GroupEntity create(@NonNull String name, @Nullable String description) throws SqlException {
		GroupEntity group = new GroupEntity(name, description, Instant.now());
		this.database.from(GROUPS).insert(group).execute();
		return group;
	}
	
	/**
	 * Renames a group and changes its description, the members and grants move with the name in the same transaction.<br>
	 *
	 * @param newName The new name, null keeps the name
	 * @param description The new description, empty removes it, null keeps it
	 */
	public void update(@NonNull String name, @Nullable String newName, @Nullable String description) throws SqlException {
		this.database.inTransaction(transaction -> {
			if (description != null) {
				transaction.from(GROUPS).update().set(GROUP_DESCRIPTION, description.isEmpty() ? null : description).where(Sql.equalTo(GROUP_NAME, name)).execute();
			}
			if (newName != null && !newName.equals(name)) {
				transaction.from(GROUPS).update().set(GROUP_NAME, newName).where(Sql.equalTo(GROUP_NAME, name)).execute();
				transaction.from(GROUP_MEMBERS).update().set(MEMBER_GROUP, newName).where(Sql.equalTo(MEMBER_GROUP, name)).execute();
				transaction.from(GRANTS).update().set(GRANT_SUBJECT, newName).where(grantCondition(name)).execute();
			}
			return null;
		});
	}
	
	/**
	 * Deletes a group with its memberships and grants.<br>
	 */
	public int delete(@NonNull String name) throws SqlException {
		return this.database.inTransaction(transaction -> {
			transaction.from(GROUP_MEMBERS).delete().where(Sql.equalTo(MEMBER_GROUP, name)).execute();
			transaction.from(GRANTS).delete().where(grantCondition(name)).execute();
			return transaction.from(GROUPS).delete().where(Sql.equalTo(GROUP_NAME, name)).execute();
		});
	}
	
	/**
	 * Returns the members of every group by group name, sorted by user name.<br>
	 */
	@NonNull
	public Map<String, List<String>> members() throws SqlException {
		Map<String, List<String>> result = new TreeMap<>();
		for (GroupMemberEntity member : this.database.from(GROUP_MEMBERS).select().orderBy(MEMBER_GROUP.ascending(), MEMBER_USERNAME.ascending()).fetch()) {
			result.computeIfAbsent(member.group(), _ -> new ArrayList<>()).add(member.username());
		}
		return result;
	}
	
	@NonNull
	public List<String> members(@NonNull String group) throws SqlException {
		return this.database.from(GROUP_MEMBERS).select(MEMBER_USERNAME).where(Sql.equalTo(MEMBER_GROUP, group)).orderBy(MEMBER_USERNAME.ascending()).fetch();
	}
	
	/**
	 * Returns the names of the groups the user is a member of, sorted by name.<br>
	 */
	@NonNull
	public List<String> groupsOf(@NonNull String username) throws SqlException {
		return this.database.from(GROUP_MEMBERS).select(MEMBER_GROUP).where(Sql.equalTo(MEMBER_USERNAME, username)).orderBy(MEMBER_GROUP.ascending()).fetch();
	}
	
	/**
	 * Adds a member, adding an existing member is not an error.<br>
	 *
	 * @return true if the user was not a member before
	 */
	public boolean addMember(@NonNull String group, @NonNull String username) throws SqlException {
		return this.database.from(GROUP_MEMBERS).insert(new GroupMemberEntity(group, username), MEMBER_GROUP, MEMBER_USERNAME).execute() > 0;
	}
	
	/**
	 * @return true if the user was a member
	 */
	public boolean removeMember(@NonNull String group, @NonNull String username) throws SqlException {
		return this.database.from(GROUP_MEMBERS).delete().where(memberCondition(group, username)).execute() > 0;
	}
}
