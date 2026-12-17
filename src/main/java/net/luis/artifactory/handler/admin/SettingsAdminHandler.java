package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.database.entity.InstanceSettingEntity;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.dto.response.JobResponse;
import net.luis.artifactory.dto.response.SettingResponse;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.AuditService;
import net.luis.artifactory.scheduler.JobStatus;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.settings.SettingChange;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import tools.jackson.databind.JsonNode;

import java.util.*;

/**
 * The runtime settings of the instance and the scheduled jobs (administrators only).<br>
 */
public class SettingsAdminHandler {
	
	private final Services services;
	
	public SettingsAdminHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}
	
	/**
	 * Reads the body of a settings change, a json object of new values by key.<br>
	 */
	@NonNull
	static Map<String, JsonNode> changes(@NonNull Context ctx) {
		JsonNode body = ctx.bodyAsClass(JsonNode.class);
		if (body == null || !body.isObject()) {
			throw HttpError.badRequest("The body must be a json object of the new values by setting key");
		}
		Map<String, JsonNode> changes = new LinkedHashMap<>();
		body.properties().forEach(entry -> changes.put(entry.getKey(), entry.getValue()));
		return changes;
	}
	
	@NonNull
	private List<SettingResponse> responses() {
		List<SettingResponse> result = new ArrayList<>();
		for (Setting<?> setting : this.services.settings().settings()) {
			InstanceSettingEntity stored = this.services.settings().stored(setting);
			result.add(stored == null ? SettingResponse.of(setting, null, null, null) : SettingResponse.of(setting, stored.value(), stored.updatedAt(), stored.updatedBy()));
		}
		return result;
	}
	
	@OpenApi(
		summary = "List the runtime settings of the instance with their values (admin)",
		operationId = "listSettings",
		path = "/api/settings",
		methods = HttpMethod.GET,
		tags = "Settings",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = SettingResponse[].class))
	)
	public void list(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		ctx.json(this.responses());
	}
	
	@OpenApi(
		summary = "Change runtime settings of the instance (admin)",
		description = "The body is a json object of the new values by setting key, null resets a setting to its default value",
		operationId = "updateSettings",
		path = "/api/settings",
		methods = HttpMethod.PATCH,
		tags = "Settings",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = Map.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = SettingResponse[].class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void update(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		List<SettingChange> changes = this.services.settings().update(changes(ctx), principal.username());
		if (!changes.isEmpty()) {
			this.services.audit().record(principal.username(), AuditService.SETTINGS_UPDATE, null, SettingChange.keys(changes), Requests.clientIp(ctx, this.services.config()), SettingChange.describe(changes));
		}
		ctx.json(this.responses());
	}
	
	@OpenApi(
		summary = "List the scheduled jobs with their schedule and last run (admin)",
		operationId = "listJobs",
		path = "/api/jobs",
		methods = HttpMethod.GET,
		tags = "Settings",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = JobResponse[].class))
	)
	public void jobs(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		List<JobResponse> jobs = new ArrayList<>();
		for (JobStatus status : this.services.scheduler().jobs()) {
			jobs.add(this.response(status));
		}
		ctx.json(jobs);
	}
	
	@OpenApi(
		summary = "Run a job now, whether it is enabled or not (admin)",
		description = "The run happens in the background, the response is the job with the run in progress",
		operationId = "runJob",
		path = "/api/jobs/{name}/run",
		methods = HttpMethod.POST,
		tags = "Settings",
		pathParams = @OpenApiParam(name = "name", required = true),
		responses = {
			@OpenApiResponse(status = "202", content = @OpenApiContent(from = JobResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void run(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		String name = ctx.pathParam("name");
		if (this.services.scheduler().job(name) == null) {
			throw HttpError.notFound("No such job: " + name);
		}
		if (!this.services.scheduler().runNow(name, principal.username())) {
			throw HttpError.conflict("Job " + name + " is already running");
		}
		this.services.audit().record(principal.username(), AuditService.JOB_RUN, null, name, Requests.clientIp(ctx, this.services.config()), null);
		JobStatus status = Objects.requireNonNull(this.services.scheduler().job(name));
		ctx.status(202).json(this.response(status));
	}
	
	@NonNull
	private JobResponse response(@NonNull JobStatus status) throws SqlException {
		return JobResponse.of(status, this.services.scheduler().repositories(status.job().name()));
	}
}
