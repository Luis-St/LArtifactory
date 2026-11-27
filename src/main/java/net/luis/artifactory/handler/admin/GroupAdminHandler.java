package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.database.entity.GroupEntity;
import net.luis.artifactory.dto.request.CreateGroupRequest;
import net.luis.artifactory.dto.request.UpdateGroupRequest;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.dto.response.GroupResponse;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.AuditService;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * Administration of groups and their members, the permissions of a group are granted with {@code /api/permissions}.<br>
 * <p>
 *     A group never grants administration, that stays a flag of the user: a membership change would otherwise make an administrator
 *     without the user list showing it, and the protection of the last administrator would have to follow every group.
 * </p>
 */
public class GroupAdminHandler {
	
	private static final int MAX_DESCRIPTION_LENGTH = 1024;
	private final Services services;
	
	public GroupAdminHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}
	
	@Nullable
	private static String description(@Nullable String description) {
		if (description == null) {
			return null;
		}
		String value = description.strip();
		if (value.length() > MAX_DESCRIPTION_LENGTH) {
			throw HttpError.badRequest("description must have at most " + MAX_DESCRIPTION_LENGTH + " characters");
		}
		return value;
	}
	
	private static void validateName(@Nullable String name) {
		if (name == null || !UserAdminHandler.NAME.matcher(name).matches()) {
			throw HttpError.badRequest("Invalid group name, allowed: " + UserAdminHandler.NAME.pattern());
		}
	}
	
	@OpenApi(
		summary = "List groups with their members (admin)",
		operationId = "listGroups",
		path = "/api/groups",
		methods = HttpMethod.GET,
		tags = "Groups",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = GroupResponse[].class))
	)
	public void list(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		Map<String, List<String>> members = this.services.groups().members();
		ctx.json(this.services.groups().list().stream().map(group -> GroupResponse.of(group, members.getOrDefault(group.name(), List.of()))).toList());
	}
	
	@OpenApi(
		summary = "Get a group with its members (admin)",
		operationId = "getGroup",
		path = "/api/groups/{name}",
		methods = HttpMethod.GET,
		tags = "Groups",
		pathParams = @OpenApiParam(name = "name", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = GroupResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void get(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		GroupEntity group = this.require(ctx);
		ctx.json(GroupResponse.of(group, this.services.groups().members(group.name())));
	}
	
	@OpenApi(
		summary = "Create a group (admin)",
		operationId = "createGroup",
		path = "/api/groups",
		methods = HttpMethod.POST,
		tags = "Groups",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = CreateGroupRequest.class)),
		responses = {
			@OpenApiResponse(status = "201", content = @OpenApiContent(from = GroupResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", description = "A member does not exist", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void create(@NonNull Context ctx) throws Exception {
		Principal admin = this.services.auth().requireAdmin(ctx);
		CreateGroupRequest request = ctx.bodyAsClass(CreateGroupRequest.class);
		validateName(request.name());
		String description = description(request.description());
		// Names that differ only by case look alike in permission lists, as with users
		if (this.services.groups().existsIgnoreCase(request.name(), null)) {
			throw HttpError.conflict("Group " + request.name() + " already exists (group names are compared without case)");
		}
		Set<String> members = new TreeSet<>(Objects.requireNonNullElse(request.members(), List.of()));
		for (String member : members) {
			if (member == null || this.services.users().get(member) == null) {
				throw HttpError.notFound("No such user: " + member);
			}
		}
		GroupEntity group = this.services.groups().create(request.name(), description == null || description.isEmpty() ? null : description);
		String address = Requests.clientIp(ctx, this.services.config());
		this.services.audit().record(admin.username(), AuditService.GROUP_CREATE, null, group.name(), address, members.isEmpty() ? null : "members=" + String.join(",", members));
		for (String member : members) {
			this.services.groups().addMember(group.name(), member);
		}
		ctx.status(201).json(GroupResponse.of(group, List.copyOf(members)));
	}
	
	@OpenApi(
		summary = "Rename a group or change its description (admin)",
		description = "The members and the permissions of the group move with its new name",
		operationId = "updateGroup",
		path = "/api/groups/{name}",
		methods = HttpMethod.PATCH,
		tags = "Groups",
		pathParams = @OpenApiParam(name = "name", required = true),
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = UpdateGroupRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = GroupResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void update(@NonNull Context ctx) throws Exception {
		Principal admin = this.services.auth().requireAdmin(ctx);
		GroupEntity group = this.require(ctx);
		UpdateGroupRequest request = ctx.bodyAsClass(UpdateGroupRequest.class);
		String newName = request.name() == null || request.name().equals(group.name()) ? null : request.name();
		if (newName != null) {
			validateName(newName);
			if (this.services.groups().existsIgnoreCase(newName, group.name())) {
				throw HttpError.conflict("Group " + newName + " already exists (group names are compared without case)");
			}
		}
		String description = description(request.description());
		this.services.groups().update(group.name(), newName, description);
		List<String> changes = new ArrayList<>();
		if (newName != null) {
			changes.add("renamed from " + group.name());
		}
		if (description != null) {
			changes.add("description");
		}
		String name = newName == null ? group.name() : newName;
		if (!changes.isEmpty()) {
			this.services.audit().record(admin.username(), AuditService.GROUP_UPDATE, null, name, Requests.clientIp(ctx, this.services.config()), String.join(", ", changes));
		}
		ctx.json(GroupResponse.of(Objects.requireNonNull(this.services.groups().get(name)), this.services.groups().members(name)));
	}
	
	@OpenApi(
		summary = "Delete a group with its memberships and permissions (admin)",
		operationId = "deleteGroup",
		path = "/api/groups/{name}",
		methods = HttpMethod.DELETE,
		tags = "Groups",
		pathParams = @OpenApiParam(name = "name", required = true),
		responses = {
			@OpenApiResponse(status = "204"),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void delete(@NonNull Context ctx) throws Exception {
		Principal admin = this.services.auth().requireAdmin(ctx);
		GroupEntity group = this.require(ctx);
		this.services.groups().delete(group.name());
		this.services.audit().record(admin.username(), AuditService.GROUP_DELETE, null, group.name(), Requests.clientIp(ctx, this.services.config()), null);
		ctx.status(204);
	}
	
	@OpenApi(
		summary = "Add a user to a group (admin)",
		operationId = "addGroupMember",
		path = "/api/groups/{name}/members/{username}",
		methods = HttpMethod.PUT,
		tags = "Groups",
		pathParams = {
			@OpenApiParam(name = "name", required = true),
			@OpenApiParam(name = "username", required = true)
		},
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = GroupResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void addMember(@NonNull Context ctx) throws Exception {
		Principal admin = this.services.auth().requireAdmin(ctx);
		GroupEntity group = this.require(ctx);
		String username = ctx.pathParam("username");
		if (this.services.users().get(username) == null) {
			throw HttpError.notFound("No such user: " + username);
		}
		if (this.services.groups().addMember(group.name(), username)) {
			this.services.audit().record(admin.username(), AuditService.GROUP_MEMBER_ADD, null, group.name(), Requests.clientIp(ctx, this.services.config()), "user=" + username);
		}
		ctx.json(GroupResponse.of(group, this.services.groups().members(group.name())));
	}
	
	@OpenApi(
		summary = "Remove a user from a group (admin)",
		operationId = "removeGroupMember",
		path = "/api/groups/{name}/members/{username}",
		methods = HttpMethod.DELETE,
		tags = "Groups",
		pathParams = {
			@OpenApiParam(name = "name", required = true),
			@OpenApiParam(name = "username", required = true)
		},
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = GroupResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void removeMember(@NonNull Context ctx) throws Exception {
		Principal admin = this.services.auth().requireAdmin(ctx);
		GroupEntity group = this.require(ctx);
		String username = ctx.pathParam("username");
		if (!this.services.groups().removeMember(group.name(), username)) {
			throw HttpError.notFound(username + " is not a member of " + group.name());
		}
		this.services.audit().record(admin.username(), AuditService.GROUP_MEMBER_REMOVE, null, group.name(), Requests.clientIp(ctx, this.services.config()), "user=" + username);
		ctx.json(GroupResponse.of(group, this.services.groups().members(group.name())));
	}
	
	@NonNull
	private GroupEntity require(@NonNull Context ctx) throws Exception {
		GroupEntity group = this.services.groups().get(ctx.pathParam("name"));
		if (group == null) {
			throw HttpError.notFound("No such group: " + ctx.pathParam("name"));
		}
		return group;
	}
}
