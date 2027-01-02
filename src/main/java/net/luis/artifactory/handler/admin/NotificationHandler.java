package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.database.entity.MailNotificationEntity;
import net.luis.artifactory.dto.request.NotificationActiveRequest;
import net.luis.artifactory.dto.request.NotificationRequest;
import net.luis.artifactory.dto.response.NotificationOptionsResponse;
import net.luis.artifactory.dto.response.NotificationResponse;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.notification.NotificationService;
import org.jspecify.annotations.NonNull;

import java.util.*;

/**
 * Self service of the mail notifications, every user manages its own.<br>
 */
public class NotificationHandler {
	
	private final Services services;
	
	public NotificationHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}
	
	@NonNull
	private Principal principal(@NonNull Context ctx) throws Exception {
		return this.services.auth().requirePassword(ctx, "Managing mail notifications");
	}
	
	@NonNull
	private MailNotificationEntity require(@NonNull Context ctx, @NonNull Principal principal) throws Exception {
		MailNotificationEntity entity = this.services.notifications().get(principal.username(), ctx.pathParam("id"));
		if (entity == null) {
			throw HttpError.notFound("No such notification");
		}
		return entity;
	}
	
	/**
	 * What the user may no longer see stays stored but is not listed, saving the notification again removes it.<br>
	 */
	@NonNull
	private NotificationResponse response(@NonNull Principal principal, @NonNull MailNotificationEntity entity) throws Exception {
		NotificationService notifications = this.services.notifications();
		List<String> available = notifications.availableEvents(principal);
		boolean all = entity.allRepositories();
		Map<String, String> readable = new HashMap<>();
		if (!entity.repositoryList().isEmpty()) {
			notifications.readableRepositories(principal).forEach(repository -> readable.put(repository.id(), repository.reference()));
		}
		return new NotificationResponse(entity.id(), entity.name(), entity.description(), entity.active(), notifications.eventsOf(entity).stream().filter(event -> available.contains(event.event())).toList(),
			all ? null : entity.repositoryList().stream().filter(readable::containsKey).map(readable::get).toList(), all ? null : entity.repositoryTypeList(), entity.ownChanges(), entity.createdAt());
	}
	
	@OpenApi(
		summary = "List the mail notifications of the caller",
		operationId = "listNotifications",
		path = "/api/notifications",
		methods = HttpMethod.GET,
		tags = "Notifications",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = NotificationResponse[].class))
	)
	public void list(@NonNull Context ctx) throws Exception {
		Principal principal = this.principal(ctx);
		List<NotificationResponse> responses = new ArrayList<>();
		for (MailNotificationEntity entity : this.services.notifications().list(principal.username())) {
			responses.add(this.response(principal, entity));
		}
		ctx.json(responses);
	}
	
	@OpenApi(
		summary = "Get the events the permissions of the caller allow and where its mails are sent to",
		operationId = "getNotificationOptions",
		path = "/api/notifications/options",
		methods = HttpMethod.GET,
		tags = "Notifications",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = NotificationOptionsResponse.class))
	)
	public void options(@NonNull Context ctx) throws Exception {
		Principal principal = this.principal(ctx);
		ctx.json(new NotificationOptionsResponse(this.services.notifications().availableEvents(principal), this.services.users().security(principal.username()).email(), this.services.security().mailAvailable()));
	}
	
	@OpenApi(
		summary = "Create a mail notification of the caller",
		operationId = "createNotification",
		path = "/api/notifications",
		methods = HttpMethod.POST,
		tags = "Notifications",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = NotificationRequest.class)),
		responses = @OpenApiResponse(status = "201", content = @OpenApiContent(from = NotificationResponse.class))
	)
	public void create(@NonNull Context ctx) throws Exception {
		Principal principal = this.principal(ctx);
		MailNotificationEntity entity = this.services.notifications().create(principal, ctx.bodyAsClass(NotificationRequest.class));
		ctx.status(201).json(this.response(principal, entity));
	}
	
	@OpenApi(
		summary = "Get a mail notification of the caller",
		operationId = "getNotification",
		path = "/api/notifications/{id}",
		methods = HttpMethod.GET,
		tags = "Notifications",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = NotificationResponse.class))
	)
	public void get(@NonNull Context ctx) throws Exception {
		Principal principal = this.principal(ctx);
		ctx.json(this.response(principal, this.require(ctx, principal)));
	}
	
	@OpenApi(
		summary = "Replace a mail notification of the caller",
		operationId = "replaceNotification",
		path = "/api/notifications/{id}",
		methods = HttpMethod.PUT,
		tags = "Notifications",
		pathParams = @OpenApiParam(name = "id", required = true),
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = NotificationRequest.class)),
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = NotificationResponse.class))
	)
	public void replace(@NonNull Context ctx) throws Exception {
		Principal principal = this.principal(ctx);
		MailNotificationEntity previous = this.require(ctx, principal);
		ctx.json(this.response(principal, this.services.notifications().replace(principal, previous, ctx.bodyAsClass(NotificationRequest.class))));
	}
	
	@OpenApi(
		summary = "Turn a mail notification of the caller on or off",
		operationId = "setNotificationActive",
		path = "/api/notifications/{id}",
		methods = HttpMethod.PATCH,
		tags = "Notifications",
		pathParams = @OpenApiParam(name = "id", required = true),
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = NotificationActiveRequest.class)),
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = NotificationResponse.class))
	)
	public void setActive(@NonNull Context ctx) throws Exception {
		Principal principal = this.principal(ctx);
		MailNotificationEntity entity = this.require(ctx, principal);
		Boolean active = ctx.bodyAsClass(NotificationActiveRequest.class).active();
		if (active == null) {
			throw HttpError.badRequest("active is required");
		}
		this.services.notifications().setActive(principal.username(), entity.id(), active);
		ctx.json(this.response(principal, this.require(ctx, principal)));
	}
	
	@OpenApi(
		summary = "Delete a mail notification of the caller",
		operationId = "deleteNotification",
		path = "/api/notifications/{id}",
		methods = HttpMethod.DELETE,
		tags = "Notifications",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = @OpenApiResponse(status = "204")
	)
	public void delete(@NonNull Context ctx) throws Exception {
		Principal principal = this.principal(ctx);
		this.services.notifications().delete(principal.username(), this.require(ctx, principal).id());
		ctx.status(204);
	}
	
	@OpenApi(
		summary = "Send the events of a mail notification with sample values to the caller",
		operationId = "testNotification",
		path = "/api/notifications/{id}/test",
		methods = HttpMethod.POST,
		tags = "Notifications",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = @OpenApiResponse(status = "204")
	)
	public void test(@NonNull Context ctx) throws Exception {
		Principal principal = this.principal(ctx);
		this.services.notifications().test(principal, this.require(ctx, principal));
		ctx.status(204);
	}
}
