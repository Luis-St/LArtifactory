package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * Base class of the handlers implementing the wire protocol of a package ecosystem.<br>
 * All requests to {@code /{type}/{repository}/...} are dispatched to the handler of the repository type.<br>
 */
public abstract class FormatHandler {
	
	protected final Services services;
	protected final RemoteContent remoteContent;
	
	protected FormatHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
		this.remoteContent = new RemoteContent(services);
	}
	
	/**
	 * The answer to a publish, change or delete of a remote or virtual repository, the request is valid but the repository does not support the method.<br>
	 */
	@NonNull
	protected static HttpError readOnly() {
		return HttpError.of(405, "Can not change a remote or virtual repository, they are read only");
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
	
	/**
	 * Whether the repository stores its own artifacts, proxies an upstream or aggregates other repositories.<br>
	 */
	@NonNull
	protected RepositoryClass classOf(@NonNull RepositoryEntity repository) throws SqlException {
		return this.services.repositories().classOf(repository.name());
	}
	
	/**
	 * Returns the members of a virtual repository the caller can read at least a part of, in their resolution order. Members of another type and virtual members
	 * are skipped, virtual repositories are never resolved recursively to avoid cycles.<br>
	 * Members the caller can not read are skipped as well, so aggregating a private repository in a public virtual repository does not publish it.<br>
	 */
	@NonNull
	protected List<RepositoryAccess> members(@NonNull RepositoryEntity repository, @Nullable Principal principal) throws SqlException {
		AccessResolver resolver = this.services.auth().resolver(principal);
		List<RepositoryAccess> members = new ArrayList<>();
		for (VirtualMemberEntity member : this.services.repositories().virtualMembers(repository.name())) {
			RepositoryEntity memberRepository = this.services.repositories().get(member.member());
			if (memberRepository == null || !memberRepository.type().equals(repository.type()) || this.services.repositories().classOf(memberRepository.name()) == RepositoryClass.VIRTUAL) {
				continue;
			}
			RepositoryAccess access = resolver.access(memberRepository);
			if (access.allowsAny(AccessLevel.READ)) {
				members.add(access);
			}
		}
		return members;
	}
	
	/**
	 * Returns the members of a virtual repository that allow the caller to read the package, in their resolution order.<br>
	 */
	@NonNull
	protected List<RepositoryAccess> members(@NonNull RepositoryEntity repository, @Nullable Principal principal, @NonNull String packageName) throws SqlException {
		return this.members(repository, principal).stream().filter(member -> member.allows(AccessLevel.READ, packageName)).toList();
	}
	
	/**
	 * Returns the upstream configuration of a remote repository.<br>
	 *
	 * @throws HttpError 404 if the repository has none
	 */
	@NonNull
	protected RemoteConfigEntity remoteConfig(@NonNull RepositoryEntity repository) throws SqlException {
		RemoteConfigEntity remote = this.services.repositories().remoteConfig(repository.name());
		if (remote == null) {
			throw HttpError.notFound("Remote repository " + repository.name() + " has no upstream");
		}
		return remote;
	}
	
	@NonNull
	protected String repositoryUrl(@NonNull Context ctx, @NonNull RepositoryEntity repository) {
		if (Boolean.TRUE.equals(ctx.attribute(RepositoryDispatcher.HOST_MAPPED_ATTRIBUTE))) {
			return Requests.baseUrl(ctx, this.services.config());
		}
		return Requests.baseUrl(ctx, this.services.config()) + "/" + this.type().id() + "/" + repository.name();
	}
}
