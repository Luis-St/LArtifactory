package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.database.entity.TrustedKeyEntity;
import net.luis.artifactory.dto.request.TrustedKeyRequest;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.dto.response.SignaturesResponse;
import net.luis.artifactory.dto.response.SigningKeyResponse;
import net.luis.artifactory.dto.response.TrustedKeyResponse;
import net.luis.artifactory.handler.format.FormatHandler;
import net.luis.artifactory.handler.format.MavenHandler;
import net.luis.artifactory.handler.format.RepositoryDispatcher;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.AuditService;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.scheduler.JobContext;
import net.luis.artifactory.scheduler.JobDefinition;
import net.luis.artifactory.signing.SignatureService;
import net.luis.artifactory.signing.TrustedKey;
import org.jspecify.annotations.NonNull;

import java.time.Duration;
import java.util.*;

/**
 * The trusted keys of repositories, the signature status of versions and the public signing keys of the server.<br>
 */
public class SignatureHandler {

	public static final String SIGNATURE_JOB = "signatures";
	private final Services services;
	private final RepositoryDispatcher dispatcher;

	public SignatureHandler(@NonNull Services services, @NonNull RepositoryDispatcher dispatcher) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
		this.dispatcher = Objects.requireNonNull(dispatcher, "Dispatcher must not be null");
	}

	/**
	 * Verifies the files of every repository with a signature policy whose stored result is outdated, after a trusted key was added or removed and once a day.<br>
	 * A result is also verified again on first use, the job keeps the status of the version pages current and the first download of a repository that requires signatures fast.<br>
	 */
	@NonNull
	public static JobDefinition signatureJob(@NonNull Services services, @NonNull RepositoryDispatcher dispatcher) {
		return JobDefinition.builder(SIGNATURE_JOB, "Signature verification", (JobContext context) -> {
			FormatHandler.SignatureSummary summary = new FormatHandler.SignatureSummary(0, 0);
			int repositories = 0;
			for (RepositoryEntity repository : services.repositories().list()) {
				if (context.cancelled()) {
					break;
				}
				RepositoryType type = RepositoryType.byId(repository.type());
				if (type == null || services.signatures().policy(repository.id()) == SignatureService.Policy.OFF) {
					continue;
				}
				summary = summary.plus(dispatcher.handler(type).verifySignatures(repository));
				repositories++;
			}
			return "Verified " + summary.files() + " files of " + repositories + " repositories, " + summary.valid() + " of them have a valid signature";
		}).description("Checks the signatures of the files of repositories with a signature policy again, so that added or removed trusted keys are reflected in the results")
			.interval(Duration.ofDays(1))
			.build();
	}

	@NonNull
	private RepositoryEntity require(@NonNull Context ctx) throws Exception {
		return this.services.repositories().require(ctx.pathParam("type"), ctx.pathParam("name"));
	}

	@NonNull
	private RepositoryEntity requireVerifying(@NonNull Context ctx) throws Exception {
		RepositoryEntity repository = this.require(ctx);
		RepositoryClass kind = this.services.repositories().classOf(repository.id());
		if (!SignatureService.supportsPolicy(repository.type(), kind)) {
			throw HttpError.badRequest(kind.name().toLowerCase(Locale.ROOT) + " " + repository.type() + " repositories do not verify signatures");
		}
		return repository;
	}

	@NonNull
	private List<TrustedKeyResponse> keys(@NonNull RepositoryEntity repository) throws Exception {
		return this.services.signatures().trustedKeys().list(repository.id()).stream().map(TrustedKeyResponse::of).toList();
	}

	@OpenApi(
		summary = "List the public keys a repository trusts for the verification of signatures (admin)",
		operationId = "listTrustedKeys",
		path = "/api/repositories/{type}/{name}/trusted-keys",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = TrustedKeyResponse[].class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void list(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		ctx.json(this.keys(this.requireVerifying(ctx)));
	}

	@OpenApi(
		summary = "Add public keys a repository trusts for the verification of signatures (admin)",
		description = "Maven and PyPI repositories trust armored OpenPGP public keys, OCI repositories PEM public keys of cosign and PEM certificates of Notation. "
			+ "Several keys can be added at once, a key the repository already trusts is kept. The files of the repository are verified again in the background",
		operationId = "addTrustedKeys",
		path = "/api/repositories/{type}/{name}/trusted-keys",
		methods = HttpMethod.POST,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = TrustedKeyRequest.class)),
		responses = {
			@OpenApiResponse(status = "201", content = @OpenApiContent(from = TrustedKeyResponse[].class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void add(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		RepositoryEntity repository = this.requireVerifying(ctx);
		TrustedKeyRequest request = ctx.bodyAsClass(TrustedKeyRequest.class);
		if (request.key() == null || request.key().isBlank()) {
			throw HttpError.badRequest("Missing key");
		}
		List<TrustedKey> keys;
		try {
			keys = TrustedKey.parse(request.key());
		} catch (IllegalArgumentException e) {
			throw HttpError.badRequest(e.getMessage());
		}
		Set<String> kinds = SignatureService.keyKinds(repository.type());
		for (TrustedKey key : keys) {
			if (!kinds.contains(key.kind())) {
				throw HttpError.badRequest(repository.type() + " repositories do not use " + key.kind() + " keys, they trust " + String.join(" and ", new TreeSet<>(kinds)) + " keys");
			}
		}
		List<TrustedKeyEntity> added = this.services.signatures().trustedKeys().add(repository.id(), keys, principal.username());
		for (TrustedKeyEntity key : added) {
			this.services.audit().record(principal.username(), AuditService.TRUSTED_KEY_ADD, repository.reference(), key.fingerprint(), Requests.clientIp(ctx, this.services.config()), key.userIds());
		}
		if (!added.isEmpty()) {
			this.services.scheduler().runNow(SIGNATURE_JOB, principal.username());
		}
		ctx.status(201).json(this.keys(repository));
	}

	@OpenApi(
		summary = "Remove a public key a repository trusts (admin)",
		description = "The files of the repository are verified again in the background, signatures of the key become signatures of an unknown key",
		operationId = "removeTrustedKey",
		path = "/api/repositories/{type}/{name}/trusted-keys/{fingerprint}",
		methods = HttpMethod.DELETE,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true), @OpenApiParam(name = "fingerprint", required = true) },
		responses = {
			@OpenApiResponse(status = "204"),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void remove(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		RepositoryEntity repository = this.require(ctx);
		String fingerprint = ctx.pathParam("fingerprint");
		if (!this.services.signatures().trustedKeys().remove(repository.id(), fingerprint)) {
			throw HttpError.notFound("Repository " + repository.name() + " does not trust the key " + fingerprint);
		}
		this.services.audit().record(principal.username(), AuditService.TRUSTED_KEY_REMOVE, repository.reference(), fingerprint, Requests.clientIp(ctx, this.services.config()), null);
		this.services.scheduler().runNow(SIGNATURE_JOB, principal.username());
		ctx.status(204);
	}

	@OpenApi(
		summary = "The signature status of the files of a version",
		description = "Each signed file (a Maven artifact, a PyPI distribution, an OCI manifest) with the result of the verification against the trusted keys of the repository "
			+ "(valid, invalid, unknown-key, unsigned or unverified), the signatures with their key fingerprint, and whether the server serves a signature of its own",
		operationId = "getSignatures",
		path = "/api/repositories/{type}/{name}/signatures",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		queryParams = {
			@OpenApiParam(name = "package", required = true),
			@OpenApiParam(name = "version", required = true)
		},
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = SignaturesResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void signatures(@NonNull Context ctx) throws Exception {
		RepositoryEntity repository = this.require(ctx);
		RepositoryAccess access = this.services.auth().authorizeAny(ctx, repository, AccessLevel.READ, "Basic realm=\"" + repository.name() + "\"");
		String name = Objects.requireNonNullElse(ctx.queryParam("package"), "").strip();
		String version = Objects.requireNonNullElse(ctx.queryParam("version"), "").strip();
		if (name.isEmpty() || version.isEmpty()) {
			throw HttpError.badRequest("Missing query parameter package or version");
		}
		if (!access.allowsVersion(AccessLevel.READ, name, version)) {
			throw HttpError.notFound("No such version: " + name + " " + version);
		}
		RepositoryType type = Objects.requireNonNull(RepositoryType.byId(repository.type()));
		ctx.json(new SignaturesResponse(this.services.signatures().policy(repository.id()).id(), this.services.signatures().signs(repository.id()),
			this.dispatcher.handler(type).signatures(access, name, version)));
	}

	@OpenApi(
		summary = "The public key the server signs the content of a repository with",
		description = "The key that signs the indexes of a Debian repository, or the artifacts of a Maven repository that signs its artifacts, 404 for every other repository",
		operationId = "getSigningKey",
		path = "/api/repositories/{type}/{name}/signing-key",
		methods = HttpMethod.GET,
		tags = "Repositories",
		pathParams = { @OpenApiParam(name = "type", required = true), @OpenApiParam(name = "name", required = true) },
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = SigningKeyResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void signingKey(@NonNull Context ctx) throws Exception {
		RepositoryEntity repository = this.require(ctx);
		this.services.auth().authorizeAny(ctx, repository, AccessLevel.READ, "Basic realm=\"" + repository.name() + "\"");
		if (RepositoryType.DEBIAN.id().equals(repository.type())) {
			ctx.json(SigningKeyResponse.of(this.services.signingKeys().debian(), "public.key"));
		} else if (RepositoryType.MAVEN.id().equals(repository.type()) && this.services.signatures().signs(repository.id())) {
			ctx.json(SigningKeyResponse.of(this.services.signingKeys().maven(), MavenHandler.PUBLIC_KEY));
		} else {
			throw HttpError.notFound("The server does not sign the content of " + repository.name());
		}
	}
}
