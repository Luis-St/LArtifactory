package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.database.entity.MailNotificationEntity;
import net.luis.artifactory.dto.request.NotificationSettingsRequest;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.dto.response.NotificationSettingsResponse;
import net.luis.artifactory.notification.NotificationService;
import org.jspecify.annotations.NonNull;

import java.util.List;
import java.util.Objects;

/**
 * Self service of the mail notifications, every user chooses the events it gets a mail about.<br>
 */
public class NotificationHandler {
	
	private static final String ACTION = "Changing the mail notifications";
	private final Services services;
	
	public NotificationHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}
	
	@OpenApi(
		summary = "Get the mail notifications of the caller and the events its permissions allow",
		operationId = "getNotificationSettings",
		path = "/api/account/notifications",
		methods = HttpMethod.GET,
		tags = "Account",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = NotificationSettingsResponse.class))
	)
	public void get(@NonNull Context ctx) throws Exception {
		this.respond(ctx, this.services.auth().requirePassword(ctx, ACTION));
	}
	
	@OpenApi(
		summary = "Replace the mail notifications of the caller",
		description = "Events the caller has no permission for are rejected. The permissions are checked again for every mail",
		operationId = "updateNotificationSettings",
		path = "/api/account/notifications",
		methods = HttpMethod.PUT,
		tags = "Account",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = NotificationSettingsRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = NotificationSettingsResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void update(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requirePassword(ctx, ACTION);
		NotificationSettingsRequest request = ctx.bodyAsClass(NotificationSettingsRequest.class);
		this.services.notifications().update(principal, request.events() == null ? List.of() : request.events(), request.repositories(), Boolean.TRUE.equals(request.ownChanges()));
		this.respond(ctx, principal);
	}
	
	private void respond(@NonNull Context ctx, @NonNull Principal principal) throws Exception {
		NotificationService notifications = this.services.notifications();
		MailNotificationEntity settings = notifications.settings(principal.username());
		List<String> available = notifications.availableEvents(principal);
		List<String> readable = notifications.readableRepositories(principal);
		List<String> repositories = settings.repositoryList();
		// What the user may no longer see stays stored but is not listed, saving the settings again removes it
		ctx.json(new NotificationSettingsResponse(available, settings.eventList().stream().filter(available::contains).toList(),
			repositories == null ? null : repositories.stream().filter(readable::contains).toList(), settings.ownChanges(),
			this.services.users().security(principal.username()).email(), this.services.security().mailAvailable()));
	}
}
