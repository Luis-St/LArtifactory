package net.luis.artifactory.handler.format;

import io.javalin.http.Context;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.*;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.ArtifactService;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.signing.FileSignature;
import net.luis.artifactory.storage.StoredBlob;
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
	
	/**
	 * Publishes an upload of the web ui, a type implements it with the validation and the storage of its own protocol,
	 * so an upload of the web ui is checked like a publish of the native client.<br>
	 *
	 * @throws HttpError 400 if the type does not support uploads of the web ui
	 */
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		throw HttpError.badRequest(this.type().id() + " repositories do not support uploads through the web ui");
	}
	
	//region Signatures
	
	/**
	 * The signature status of the files of a version, verified with the trusted keys of the repository, empty if the type verifies no signatures.<br>
	 */
	@NonNull
	public List<FileSignature> signatures(@NonNull RepositoryAccess access, @NonNull String packageName, @NonNull String version) throws Exception {
		return List.of();
	}
	
	/**
	 * Verifies the signatures of every file of a repository whose stored result is outdated, run by the signature job after the trusted keys changed.<br>
	 *
	 * @return The number of files that were verified and how many of them have a valid signature
	 */
	public SignatureSummary verifySignatures(@NonNull RepositoryEntity repository) throws Exception {
		return new SignatureSummary(0, 0);
	}
	
	/**
	 * The number of verified files of a repository and of those with a valid signature.<br>
	 */
	public record SignatureSummary(int files, int valid) {
		
		@NonNull
		public SignatureSummary plus(@NonNull SignatureSummary other) {
			return new SignatureSummary(this.files + other.files, this.valid + other.valid);
		}
	}
	//endregion
	
	//region Promotion
	
	/**
	 * Copies or moves versions into the target repository in one transaction, so a conflict of one version leaves the target unchanged.<br>
	 * The files are recorded with the content of the source files, nothing is copied in the blob store because blobs are content addressed.
	 * The derived content of the formats (indexes, metadata documents, version lists) is generated from the stored versions and files,
	 * so the target serves the promoted versions as soon as the transaction is committed.<br>
	 */
	public Promotion.@NonNull Result promote(@NonNull Promotion promotion) throws Exception {
		List<PromotedVersion> plans = this.plan(promotion);
		for (PromotedVersion plan : plans) {
			this.checkAccess(promotion, plan);
		}
		for (PromotedVersion plan : plans) {
			this.validatePromoted(promotion, plan);
		}
		return this.services.artifacts().transaction(work -> {
			boolean changed = false;
			int files = 0;
			for (PromotedVersion plan : plans) {
				this.checkSources(work, promotion, plan);
				this.checkPromotion(work, promotion, plan);
				changed |= this.applyPromotion(work, promotion, plan);
				files += plan.files().size();
			}
			if (promotion.move()) {
				for (PromotedVersion plan : plans) {
					this.removePromoted(work, promotion, plan);
				}
			}
			return new Promotion.Result(promotion.versions(), files, changed || promotion.move());
		});
	}
	
	/**
	 * Collects what the promotion copies, by default every requested version with its files.<br>
	 */
	@NonNull
	protected List<PromotedVersion> plan(@NonNull Promotion promotion) throws Exception {
		List<PromotedVersion> plans = new ArrayList<>();
		for (String version : promotion.versions()) {
			plans.add(this.planPromotion(promotion, Objects.requireNonNull(promotion.packageName()), version));
		}
		return plans;
	}
	
	/**
	 * Collects a version of the source with its stored files.<br>
	 *
	 * @throws HttpError 404 if the source has no such version the caller can read, 409 if no file of it is stored (a remote version that is not cached)
	 */
	@NonNull
	protected PromotedVersion planPromotion(@NonNull Promotion promotion, @NonNull String packageName, @NonNull String version) throws Exception {
		RepositoryEntity source = promotion.source().repository();
		PackageVersionEntity entity = this.services.packages().get(source.name(), packageName, version);
		if (entity == null || !promotion.source().allowsVersion(AccessLevel.READ, packageName, version)) {
			throw HttpError.notFound("No such version " + packageName + " " + version + " in repository " + source.name());
		}
		List<FileEntity> files = this.services.artifacts().listByVersion(source.name(), packageName, version);
		if (files.isEmpty()) {
			throw HttpError.conflict("Version " + packageName + " " + version + " has no stored files in repository " + source.name() + (promotion.sourceKind() == RepositoryClass.REMOTE ? ", it is not cached" : ""));
		}
		List<PromotedFile> promoted = files.stream().map(PromotedFile::of).toList();
		return new PromotedVersion(packageName, version, entity, entity.metadata(), promoted, Map.of());
	}
	
	/**
	 * Requires the levels of the promotion: reading every file of the source, writing every file into the target and for a move deleting the files of the source.<br>
	 */
	protected void checkAccess(@NonNull Promotion promotion, @NonNull PromotedVersion plan) {
		RepositoryAccess source = promotion.source();
		RepositoryAccess target = promotion.target();
		if (plan.packageName() != null && plan.version() != null) {
			if (!target.allowsVersion(AccessLevel.WRITE, plan.packageName(), plan.version())) {
				throw target.forbidden(AccessLevel.WRITE, plan.packageName());
			}
			if (promotion.move() && !source.allowsVersion(AccessLevel.DELETE, plan.packageName(), plan.version())) {
				throw source.forbidden(AccessLevel.DELETE, plan.packageName());
			}
		}
		boolean pathBased = AccessPattern.pathBased(this.type());
		for (PromotedFile file : plan.files()) {
			if (!file.checked()) {
				continue;
			}
			if (file.source() != null && !source.allowsFile(AccessLevel.READ, file.source())) {
				throw source.forbidden(AccessLevel.READ, pathBased ? file.source().path() : file.source().packageName());
			}
			if (promotion.move() && file.source() != null && !source.allowsFile(AccessLevel.DELETE, file.source())) {
				throw source.forbidden(AccessLevel.DELETE, pathBased ? file.source().path() : file.source().packageName());
			}
			String subject = pathBased ? file.path() : file.packageName();
			if (!target.allows(AccessLevel.WRITE, subject)) {
				throw target.forbidden(AccessLevel.WRITE, subject);
			}
		}
	}
	
	/**
	 * Checks the files of a promoted version against the rules an upload into the target has to follow, before anything is recorded.<br>
	 * A promotion records the files without the upload path of the format, so every rule a format checks on upload (e.g. a required signature)
	 * has to be checked here as well, nothing by default.<br>
	 *
	 * @throws HttpError 400 if a file violates a rule of the target
	 */
	protected void validatePromoted(@NonNull Promotion promotion, @NonNull PromotedVersion plan) throws Exception {}
	
	/**
	 * Reads the source files of a promoted version again inside the transaction of the promotion,
	 * a file that was deleted or replaced since the plan would otherwise be recorded with a blob that may be released.<br>
	 *
	 * @throws HttpError 409 if a source file changed since the promotion was planned
	 */
	private void checkSources(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		for (PromotedFile file : plan.files()) {
			FileEntity source = file.source();
			if (source == null) {
				continue;
			}
			FileEntity current = this.services.artifacts().get(work, source.repository(), source.path());
			if (current == null || !current.sha256().equals(source.sha256())) {
				throw HttpError.conflict(source.path() + " changed in repository " + source.repository() + " while it was promoted, promote it again");
			}
		}
	}
	
	/**
	 * Checks rules of the format against the content of the target inside the transaction of the promotion, nothing by default.<br>
	 */
	protected void checkPromotion(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {}
	
	/**
	 * Whether a file of the target with other content may be replaced, the immutability of the target decides like for an upload.<br>
	 */
	protected boolean mayReplace(@NonNull RepositoryEntity target, @NonNull String path) {
		return target.allowRedeploy();
	}
	
	/**
	 * Records the files, the version and the tags of a promoted version in the target.<br>
	 * A file the target already stores with the same content is kept, so promoting a version again changes nothing.<br>
	 *
	 * @return Whether the target changed
	 * @throws HttpError 409 if the target stores a file at a path with other content and may not replace it
	 */
	protected boolean applyPromotion(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		RepositoryEntity target = promotion.target().repository();
		String username = promotion.username();
		boolean changed = false;
		boolean replaced = false;
		for (PromotedFile file : plan.files()) {
			FileEntity existing = this.services.artifacts().get(work, target.name(), file.path());
			if (existing != null && existing.sha256().equals(file.blob().sha256())) {
				continue;
			}
			if (existing != null && !this.mayReplace(target, file.path())) {
				String subject = plan.packageName() == null ? file.path() : plan.packageName() + " " + plan.version();
				throw HttpError.conflict(subject + " already exists in repository " + target.name() + " with other content, released versions are immutable");
			}
			this.services.artifacts().copy(work, target.name(), file.path(), file.blob(), file.contentType(), file.packageName(), file.version(), file.metadata(), username, existing != null);
			changed = true;
			replaced |= existing != null;
		}
		if (plan.packageName() != null && plan.version() != null && plan.metadata() != null) {
			boolean created = this.services.packages().ensure(work, target.name(), plan.packageName(), plan.version(), plan.metadata(), username);
			if (!created && replaced) {
				this.services.packages().updateMetadata(work, target.name(), plan.packageName(), plan.version(), plan.metadata());
			}
			// A yanked or unlisted version stays yanked, it is not resolved by new builds in the target either
			if (created && plan.entity() != null && plan.entity().yanked()) {
				this.services.packages().setYanked(work, target.name(), plan.packageName(), plan.version(), true);
			}
			changed |= created;
		}
		return this.promoteTags(work, promotion, plan) || changed;
	}
	
	/**
	 * Sets the tags of a promoted version in the target, nothing by default.<br>
	 *
	 * @return Whether a tag changed
	 */
	protected boolean promoteTags(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		return false;
	}
	
	/**
	 * Deletes a moved version from the source, its files, the version and the tags that point to it.<br>
	 */
	protected void removePromoted(@NonNull UnitOfWork work, @NonNull Promotion promotion, @NonNull PromotedVersion plan) throws SqlException {
		String source = promotion.source().repository().name();
		String packageName = Objects.requireNonNull(plan.packageName());
		String version = Objects.requireNonNull(plan.version());
		this.services.packages().delete(work, source, packageName, version);
		this.services.artifacts().deleteVersion(work, source, packageName, version);
		for (Map.Entry<String, String> tag : this.services.packages().tags(work, source, packageName).entrySet()) {
			if (tag.getValue().equals(version)) {
				this.services.packages().deleteTag(work, source, packageName, tag.getKey());
			}
		}
	}
	
	/**
	 * A file of a promoted version as the target records it.<br>
	 *
	 * @param path The path in the target
	 * @param metadata The metadata of the file in the target
	 * @param source The file of the source, null for a file the promotion creates (the {@code go.mod} of a cached Go module)
	 * @param checked Whether the access is checked for the file itself, false for the blobs of OCI images which the access to the image covers
	 */
	protected record PromotedFile(@NonNull String path, @NonNull StoredBlob blob, @NonNull String contentType, @Nullable String packageName, @Nullable String version,
								  @Nullable String metadata, @Nullable FileEntity source, boolean checked) {
		
		/**
		 * The file at the same path in the target, with the same package, version and metadata.<br>
		 */
		@NonNull
		static PromotedFile of(@NonNull FileEntity file) {
			return new PromotedFile(file.path(), ArtifactService.blobOf(file), file.contentType(), file.packageName(), file.version(), file.metadata(), file, true);
		}
	}
	
	/**
	 * A promoted version.<br>
	 *
	 * @param packageName The package, null for a path of a generic repository
	 * @param version The version, null for a path of a generic repository
	 * @param entity The version in the source, null if the source stores none (cached Maven files)
	 * @param metadata The metadata of the version in the target, null for a path of a generic repository
	 * @param files The files of the version
	 * @param tags The tags of the source that point to the version
	 */
	protected record PromotedVersion(@Nullable String packageName, @Nullable String version, @Nullable PackageVersionEntity entity, @Nullable String metadata,
									 @NonNull List<PromotedFile> files, @NonNull Map<String, String> tags) {
		
		@NonNull
		PromotedVersion withFiles(@NonNull List<PromotedFile> files) {
			return new PromotedVersion(this.packageName, this.version, this.entity, this.metadata, files, this.tags);
		}
		
		@NonNull
		PromotedVersion withMetadata(@NonNull String metadata) {
			return new PromotedVersion(this.packageName, this.version, this.entity, metadata, this.files, this.tags);
		}
		
		@NonNull
		PromotedVersion withTags(@NonNull Map<String, String> tags) {
			return new PromotedVersion(this.packageName, this.version, this.entity, this.metadata, this.files, tags);
		}
	}
	//endregion
}
