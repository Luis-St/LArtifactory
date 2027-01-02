package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.database.entity.IntegrityProblemEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.dto.request.IntegrityBulkRepairRequest;
import net.luis.artifactory.dto.request.IntegrityRepairRequest;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.dto.response.IntegrityProblemResponse;
import net.luis.artifactory.dto.response.IntegrityRepairResponse;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.integrity.IntegrityService;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.scheduler.JobRepository;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * The problems the integrity check found and their repair, administrators only, because the check is an operation of the storage and lists the files of every repository.<br>
 */
public class IntegrityHandler {

	private static final int DEFAULT_LIMIT = 100;
	private static final int MAX_LIMIT = 500;
	private final Services services;

	public IntegrityHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}

	private static long queryLong(@NonNull Context ctx, @NonNull String name, long defaultValue, long max) {
		String value = ctx.queryParam(name);
		if (value == null || value.isBlank()) {
			return defaultValue;
		}
		try {
			return Math.clamp(Long.parseLong(value.strip()), 0, max);
		} catch (NumberFormatException e) {
			throw HttpError.badRequest("Query parameter " + name + " must be a number");
		}
	}

	@Nullable
	private static String kind(@NonNull Context ctx) {
		String kind = Objects.requireNonNullElse(ctx.queryParam("kind"), "").strip();
		if (!kind.isEmpty() && !IntegrityService.KINDS.contains(kind)) {
			throw HttpError.badRequest("Query parameter kind must be one of " + String.join(", ", IntegrityService.KINDS));
		}
		return kind.isEmpty() ? null : kind;
	}

	@NonNull
	private RepositoryEntity require(@NonNull Context ctx) throws SqlException {
		return this.services.repositories().require(ctx.pathParam("type"), ctx.pathParam("name"));
	}

	/**
	 * The id of the repository the request is limited to, null for all repositories.<br>
	 */
	@Nullable
	private String repositoryFilter(@NonNull Context ctx) throws SqlException {
		String reference = Objects.requireNonNullElse(ctx.queryParam("repository"), "").strip();
		if (reference.isEmpty()) {
			return null;
		}
		RepositoryEntity repository = this.services.repositories().resolve(reference);
		if (repository == null) {
			throw HttpError.notFound("No such repository: " + reference);
		}
		return repository.id();
	}

	@NonNull
	private IntegrityProblemResponse response(@NonNull IntegrityProblemEntity problem) throws SqlException {
		return IntegrityProblemResponse.of(problem, this.services.repositories().reference(problem.repository()), this.services.repositories().classOf(problem.repository()) == RepositoryClass.REMOTE);
	}

	@Nullable
	private static String path(@NonNull Context ctx) {
		String path = Objects.requireNonNullElse(ctx.queryParam("path"), "").strip();
		return path.isEmpty() ? null : path;
	}

	private void page(@NonNull Context ctx, @Nullable String repository) throws SqlException {
		String kind = kind(ctx);
		String path = path(ctx);
		long offset = queryLong(ctx, "offset", 0, Long.MAX_VALUE);
		long limit = queryLong(ctx, "limit", DEFAULT_LIMIT, MAX_LIMIT);
		List<IntegrityProblemResponse> result = new ArrayList<>();
		for (IntegrityProblemEntity problem : this.services.integrity().problems(repository, kind, path, offset, Math.max(1, limit))) {
			result.add(this.response(problem));
		}
		ctx.header(RepositoryAdminHandler.TOTAL_COUNT_HEADER, String.valueOf(this.services.integrity().count(repository, kind, path)));
		ctx.json(result);
	}

	@OpenApi(
		summary = "List the files of all repositories whose stored content does not match their record (admin)",
		description = "The problems the integrity check found and has not seen resolved, the newest first",
		operationId = "listIntegrityProblems",
		path = "/api/integrity",
		methods = HttpMethod.GET,
		tags = "Integrity",
		queryParams = {
			@OpenApiParam(name = "repository", description = "Only problems of this repository"),
			@OpenApiParam(name = "kind", description = "missing, unreadable, size or digest"),
			@OpenApiParam(name = "path", description = "Only problems whose path contains this text, ignoring the case"),
			@OpenApiParam(name = "offset", type = Integer.class),
			@OpenApiParam(name = "limit", type = Integer.class, description = "Default " + DEFAULT_LIMIT + ", at most " + MAX_LIMIT)
		},
		responses = @OpenApiResponse(
			status = "200",
			content = @OpenApiContent(from = IntegrityProblemResponse[].class),
			headers = @OpenApiParam(name = RepositoryAdminHandler.TOTAL_COUNT_HEADER, type = Long.class)
		)
	)
	public void list(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		String repository = this.repositoryFilter(ctx);
		this.page(ctx, repository);
	}

	@OpenApi(
		summary = "How much of the stored content the integrity check covers (admin)",
		description = "The repositories the check is switched on for, their files counted by content, the files verified within the reverify interval and the open problems",
		operationId = "integrityCoverage",
		path = "/api/integrity/coverage",
		methods = HttpMethod.GET,
		tags = "Integrity",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = IntegrityService.Coverage.class))
	)
	public void coverage(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		List<String> repositories = this.services.scheduler().repositories(IntegrityService.JOB).stream().map(JobRepository::id).toList();
		ctx.json(this.services.integrity().coverage(repositories));
	}

	@OpenApi(
		summary = "List the files of a repository whose stored content does not match their record (admin)",
		operationId = "listRepositoryIntegrityProblems",
		path = "/api/repositories/{type}/{name}/integrity",
		methods = HttpMethod.GET,
		tags = "Integrity",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		queryParams = {
			@OpenApiParam(name = "kind", description = "missing, unreadable, size or digest"),
			@OpenApiParam(name = "path", description = "Only problems whose path contains this text, ignoring the case"),
			@OpenApiParam(name = "offset", type = Integer.class),
			@OpenApiParam(name = "limit", type = Integer.class, description = "Default " + DEFAULT_LIMIT + ", at most " + MAX_LIMIT)
		},
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = IntegrityProblemResponse[].class), headers = @OpenApiParam(name = RepositoryAdminHandler.TOTAL_COUNT_HEADER, type = Long.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void repository(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		this.page(ctx, this.require(ctx).id());
	}

	@OpenApi(
		summary = "Repair a file the integrity check reported (admin)",
		description = "verify reads the file again now, refetch fetches a cached file of a remote repository from the upstream again (Maven and generic repositories restore it right away, "
			+ "the other formats drop the cached copy so the next request fetches it), delete deletes the file. The repair is recorded in the audit log",
		operationId = "repairIntegrityProblem",
		path = "/api/repositories/{type}/{name}/integrity/repair",
		methods = HttpMethod.POST,
		tags = "Integrity",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = IntegrityRepairRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = IntegrityRepairResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "502", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void repair(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		RepositoryEntity repository = this.require(ctx);
		IntegrityRepairRequest request = ctx.bodyAsClass(IntegrityRepairRequest.class);
		if (request.path() == null || request.path().isBlank() || request.action() == null || request.action().isBlank()) {
			throw HttpError.badRequest("Missing path or action");
		}
		IntegrityProblemEntity problem = this.services.integrity().repair(repository, request.path(), request.action().strip(), principal.username(), Requests.clientIp(ctx, this.services.config()));
		ctx.json(new IntegrityRepairResponse(problem == null ? null : this.response(problem)));
	}

	@OpenApi(
		summary = "Repair every listed file the integrity check reported (admin)",
		description = "Applies verify or refetch to the problems matching the query parameters, at most " + IntegrityService.MAX_BULK_REPAIR + " per call, call it again while remaining is above 0. "
			+ "refetch skips files of repositories that are not remote, delete is only possible per file. Every repair is recorded in the audit log",
		operationId = "repairIntegrityProblems",
		path = "/api/integrity/repair",
		methods = HttpMethod.POST,
		tags = "Integrity",
		queryParams = {
			@OpenApiParam(name = "repository", description = "Only problems of this repository"),
			@OpenApiParam(name = "kind", description = "missing, unreadable, size or digest"),
			@OpenApiParam(name = "path", description = "Only problems whose path contains this text, ignoring the case")
		},
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = IntegrityBulkRepairRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = IntegrityService.BulkRepair.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void repairAll(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		IntegrityBulkRepairRequest request = ctx.bodyAsClass(IntegrityBulkRepairRequest.class);
		if (request.action() == null || request.action().isBlank()) {
			throw HttpError.badRequest("Missing action");
		}
		String repository = this.repositoryFilter(ctx);
		ctx.json(this.services.integrity().repairAll(repository, kind(ctx), path(ctx), request.action().strip(), principal.username(),
			Requests.clientIp(ctx, this.services.config())));
	}
}
