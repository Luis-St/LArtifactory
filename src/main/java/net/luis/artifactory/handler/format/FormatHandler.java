package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * Base class of the handlers implementing the wire protocol of a package ecosystem.<br>
 * All requests to {@code /{type}/{repository}/...} are dispatched to the handler of the repository type.<br>
 */
public abstract class FormatHandler {
	
	protected final Services services;
	
	protected FormatHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}
	
	@Nullable
	protected static String username(@Nullable Principal principal) {
		return principal == null ? null : principal.username();
	}
	
	protected static void text(@NonNull Context ctx, int status, @NonNull String body) {
		ctx.status(status).contentType("text/plain; charset=utf-8").result(body);
	}
	
	protected static void json(@NonNull Context ctx, int status, @NonNull Object body) {
		ctx.status(status).contentType("application/json").result(net.luis.artifactory.util.Json.write(body));
	}
	
	@NonNull
	public abstract RepositoryType type();
	
	/**
	 * Handles a request to the repository.<br>
	 *
	 * @param ctx The request context
	 * @param repository The repository addressed by the request
	 * @param path The raw (percent-encoded) path below the repository without leading slash, may be empty
	 */
	public abstract void handle(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull String path) throws Exception;
	
	@NonNull
	protected String challenge(@NonNull Context ctx, @NonNull RepositoryEntity repository) {
		return "Basic realm=\"" + repository.name() + "\"";
	}
	
	/**
	 * Requires the level on the whole repository, for requests that do not name a package or a path.<br>
	 */
	@Nullable
	protected Principal authorize(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull AccessLevel level) throws SqlException {
		return this.services.auth().authorize(ctx, repository, level, this.challenge(ctx, repository));
	}
	
	/**
	 * Requires the level on a package or, for path based types, a path of the repository.<br>
	 */
	@Nullable
	protected Principal authorize(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull AccessLevel level, @NonNull String subject) throws SqlException {
		return this.services.auth().authorize(ctx, repository, level, subject, this.challenge(ctx, repository));
	}
	
	/**
	 * Requires the level on at least a part of the repository, the caller filters what it lists or checks the subject once it is known.<br>
	 */
	@NonNull
	protected RepositoryAccess authorizeAny(@NonNull Context ctx, @NonNull RepositoryEntity repository, @NonNull AccessLevel level) throws SqlException {
		return this.services.auth().authorizeAny(ctx, repository, level, this.challenge(ctx, repository));
	}
	
	@NonNull
	protected String repositoryUrl(@NonNull Context ctx, @NonNull RepositoryEntity repository) {
		if (Boolean.TRUE.equals(ctx.attribute(RepositoryDispatcher.HOST_MAPPED_ATTRIBUTE))) {
			return Requests.baseUrl(ctx, this.services.config());
		}
		return Requests.baseUrl(ctx, this.services.config()) + "/" + this.type().id() + "/" + repository.name();
	}
}
