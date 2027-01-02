package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.dto.request.PromoteRequest;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.dto.response.PromoteResponse;
import net.luis.artifactory.handler.format.Promotion;
import net.luis.artifactory.handler.format.RepositoryDispatcher;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.*;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * Promotes package versions from one repository into a local repository of the same type, as a copy or a move.<br>
 */
public class PromotionHandler {

	/**
	 * The maximum number of versions of one promotion, they are promoted in one transaction.<br>
	 */
	private static final int MAX_VERSIONS = 100;
	private final Services services;
	private final RepositoryDispatcher dispatcher;

	public PromotionHandler(@NonNull Services services, @NonNull RepositoryDispatcher dispatcher) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
		this.dispatcher = Objects.requireNonNull(dispatcher, "Dispatcher must not be null");
	}

	@OpenApi(
		summary = "Copy or move package versions into a local repository of the same type",
		description = "Requires READ on the versions of the source (and DELETE for a move) and WRITE on them in the target. The versions are promoted in one transaction with their files, "
			+ "metadata and tags, a file the target stores with other content is a conflict unless the target allows redeploys. A remote source promotes its cached versions, "
			+ "versions are only moved out of a local repository. A generic repository promotes a file or a folder (path, targetPath), a Debian package can be moved into another "
			+ "distribution and component, which a cached package of a remote repository needs",
		operationId = "promote",
		path = "/api/repositories/{type}/{name}/promote",
		methods = HttpMethod.POST,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true, description = "The source repository") },
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = PromoteRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = PromoteResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "403", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "507", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void promote(@NonNull Context ctx) throws Exception {
		RepositoryEntity source = this.services.repositories().require(ctx.pathParam("type"), ctx.pathParam("name"));
		String challenge = "Basic realm=\"" + source.name() + "\"";
		Principal principal = this.services.auth().requireAuthenticated(ctx, challenge);
		RepositoryAccess sourceAccess = this.services.auth().authorizeAny(ctx, source, AccessLevel.READ, challenge);
		PromoteRequest request = ctx.bodyAsClass(PromoteRequest.class);

		if (request.target() == null || request.target().isBlank()) {
			throw HttpError.badRequest("Missing target repository");
		}
		String reference = request.target().strip();
		// A name without a type is a repository of the type of the source, nothing else can be a target
		RepositoryEntity target = reference.indexOf('/') < 0 ? this.services.repositories().find(Objects.requireNonNull(RepositoryType.byId(source.type())), reference) : this.services.repositories().resolve(reference);
		RepositoryAccess targetAccess = target == null ? null : this.services.auth().access(principal, target);
		// A repository the caller can not read is answered like a missing one, so a promotion does not reveal which repositories exist
		if (target == null || !targetAccess.allowsAny(AccessLevel.READ)) {
			throw HttpError.notFound("No such repository: " + request.target());
		}
		if (!targetAccess.allowsAny(AccessLevel.WRITE)) {
			throw targetAccess.forbidden(AccessLevel.WRITE, null);
		}
		if (!target.type().equals(source.type())) {
			throw HttpError.badRequest("The target " + target.name() + " is a " + target.type() + " repository, versions are only promoted between repositories of the same type");
		}
		if (target.id().equals(source.id())) {
			throw HttpError.badRequest("The target is the source repository");
		}
		RepositoryClass sourceKind = this.services.repositories().classOf(source.id());
		if (this.services.repositories().classOf(target.id()) != RepositoryClass.LOCAL) {
			throw HttpError.badRequest("Versions are only promoted into a local repository, " + target.name() + " is " + this.services.repositories().classOf(target.id()).name().toLowerCase(Locale.ROOT));
		}
		if (sourceKind == RepositoryClass.VIRTUAL) {
			throw HttpError.badRequest("A virtual repository stores nothing itself, promote from its members");
		}
		String mode = request.mode() == null || request.mode().isBlank() ? "copy" : request.mode().strip().toLowerCase(Locale.ROOT);
		if (!"copy".equals(mode) && !"move".equals(mode)) {
			throw HttpError.badRequest("mode must be copy or move");
		}
		boolean move = "move".equals(mode);
		if (move && sourceKind != RepositoryClass.LOCAL) {
			// The cached copy of a remote repository is fetched again on the next request, moving it would only copy it
			throw HttpError.badRequest("Versions are only moved out of a local repository, copy them from a remote repository");
		}

		RepositoryType type = Objects.requireNonNull(RepositoryType.byId(source.type()));
		String packageName = null;
		List<String> versions = List.of();
		if (type == RepositoryType.GENERIC) {
			if (request.path() == null || request.path().isBlank()) {
				throw HttpError.badRequest("Missing path, a generic repository promotes a file or a folder");
			}
		} else {
			if (request.packageName() == null || request.packageName().isBlank()) {
				throw HttpError.badRequest("Missing packageName");
			}
			packageName = request.packageName().strip();
			Set<String> requested = new LinkedHashSet<>();
			if (request.version() != null && !request.version().isBlank()) {
				requested.add(request.version().strip());
			}
			if (request.versions() != null) {
				request.versions().stream().filter(version -> version != null && !version.isBlank()).map(String::strip).forEach(requested::add);
			}
			if (requested.isEmpty()) {
				throw HttpError.badRequest("Missing version");
			}
			if (requested.size() > MAX_VERSIONS) {
				throw HttpError.badRequest("At most " + MAX_VERSIONS + " versions can be promoted at once");
			}
			versions = List.copyOf(requested);
		}

		Promotion promotion = new Promotion(sourceAccess, sourceKind, targetAccess, packageName, versions, request.path(), request.targetPath(), move, blankToNull(request.distribution()), blankToNull(request.component()));
		Promotion.Result result;
		try {
			result = this.dispatcher.handler(type).promote(promotion);
		} catch (HttpError e) {
			// The format errors are json for the clients of the format, the management api answers its own error object
			throw e.contentType() != null && !"text/plain".equals(e.contentType()) ? HttpError.of(e.status(), e.getMessage()) : e;
		}

		String ip = Requests.clientIp(ctx, this.services.config());
		String path = request.path() == null ? null : request.path().strip().replaceAll("^/+|/+$", "");
		String targetPath = path == null ? null : request.targetPath() == null || request.targetPath().isBlank() ? path : request.targetPath().strip().replaceAll("^/+|/+$", "");
		List<String> subjects = new ArrayList<>();
		if (type == RepositoryType.GENERIC) {
			subjects.add(targetPath);
		} else {
			for (String version : versions) {
				subjects.add(packageName + "@" + version);
			}
		}
		if (result.changed()) {
			for (String subject : subjects) {
				this.services.audit().record(principal.username(), AuditService.PACKAGE_PROMOTE, target.reference(), subject, ip, (move ? "moved from " : "copied from ") + source.reference());
				this.services.webhooks().dispatch(event(WebhookService.PACKAGE_PROMOTED, target, subject, packageName, principal.username())
					.with("source", source.name()).with("mode", move ? "move" : "copy"));
			}
		}
		if (move) {
			for (String subject : type == RepositoryType.GENERIC ? List.of(Objects.requireNonNull(path)) : subjects) {
				this.services.audit().record(principal.username(), AuditService.PACKAGE_DELETE, source.reference(), subject, ip, "moved to " + target.reference());
				this.services.webhooks().dispatch(event(WebhookService.PACKAGE_DELETED, source, subject, packageName, principal.username()));
			}
		}
		ctx.json(new PromoteResponse(source.reference(), target.reference(), mode, packageName, result.versions(), path, targetPath, result.files(), result.changed()));
	}

	/**
	 * Creates the webhook event of a promoted or moved subject, {@code package@version} or the path in a generic repository, which has no packages.<br>
	 */
	@NonNull
	private static WebhookEvent event(@NonNull String type, @NonNull RepositoryEntity repository, @NonNull String subject, @Nullable String packageName, @NonNull String actor) {
		boolean versioned = packageName != null && subject.startsWith(packageName + "@");
		return WebhookEvent.of(type, repository, subject)
			.with("package", versioned ? packageName : null)
			.with("version", versioned ? subject.substring(packageName.length() + 1) : null)
			.with("actor", actor);
	}
	
	@Nullable
	private static String blankToNull(@Nullable String value) {
		return value == null || value.isBlank() ? null : value.strip();
	}
}
