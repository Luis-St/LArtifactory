package net.luis.artifactory.repository;

import net.luis.artifactory.auth.CredentialCipher;
import net.luis.artifactory.database.Conditions;
import net.luis.artifactory.database.UnitOfWork;
import net.luis.artifactory.database.entity.*;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.integrity.IntegrityService;
import net.luis.artifactory.settings.RepositorySettingsService;
import net.luis.artifactory.signing.SignatureService;
import net.luis.artifactory.vulnerability.VulnerabilityService;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

import static net.luis.artifactory.database.Tables.*;

public class RepositoryService {
	
	private static final int MAX_CACHE_ENTRIES = 10_000;
	public static final Pattern NAME_PATTERN = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9._-]{0,63}");
	private final SqlDatabase database;
	private final CredentialCipher credentials;
	private final ArtifactService artifactService;
	private final RepositorySettingsService settings;
	private final DownloadStatisticsService downloads;
	private final DocumentService documents;
	private final SignatureService signatures;
	private final RepositoryLookup lookup;
	private final Map<String, RepositoryClass> kinds = new ConcurrentHashMap<>();
	
	public RepositoryService(@NonNull SqlDatabase database, @NonNull RepositoryLookup lookup, @NonNull ArtifactService artifactService, @NonNull RepositorySettingsService settings, @NonNull DownloadStatisticsService downloads, @NonNull DocumentService documents,
							 @NonNull SignatureService signatures, @NonNull CredentialCipher credentials) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.lookup = Objects.requireNonNull(lookup, "Repository lookup must not be null");
		this.credentials = Objects.requireNonNull(credentials, "Credential cipher must not be null");
		this.artifactService = Objects.requireNonNull(artifactService, "Artifact service must not be null");
		this.settings = Objects.requireNonNull(settings, "Repository settings must not be null");
		this.downloads = Objects.requireNonNull(downloads, "Download statistics must not be null");
		this.documents = Objects.requireNonNull(documents, "Document service must not be null");
		this.signatures = Objects.requireNonNull(signatures, "Signature service must not be null");
	}
	
	/**
	 * The row of the upstream configuration, with the trailing slash of the url removed and the password encrypted.<br>
	 */
	@NonNull
	private RemoteConfigEntity normalize(@NonNull RemoteConfigEntity remote) {
		String url = remote.url().endsWith("/") ? remote.url().substring(0, remote.url().length() - 1) : remote.url();
		return new RemoteConfigEntity(remote.repository(), url, remote.cacheEnabled(), remote.username(), this.credentials.seal(remote.password()), remote.upstreamKey());
	}
	
	/**
	 * Encrypts the upstream passwords that are still stored as plain text, those stored before the encryption was introduced and those of an imported backup.<br>
	 *
	 * @return The number of passwords that were encrypted
	 */
	public int sealCredentials() throws SqlException {
		int sealed = 0;
		for (RemoteConfigEntity remote : this.database.from(REMOTE_REPOSITORIES).select().fetch()) {
			if (!this.credentials.isSealed(remote.password())) {
				this.database.from(REMOTE_REPOSITORIES).update().set(REMOTE_PASSWORD, this.credentials.seal(remote.password())).where(Sql.equalTo(REMOTE_REPOSITORY, remote.repository())).execute();
				sealed++;
			}
		}
		return sealed;
	}
	
	@NonNull
	public List<RepositoryEntity> list() throws SqlException {
		return this.database.from(REPOSITORIES).select().orderBy(REPOSITORY_NAME.ascending(), REPOSITORY_TYPE.ascending()).fetch();
	}
	
	@Nullable
	public RepositoryEntity byId(@NonNull String id) throws SqlException {
		return this.lookup.byId(id);
	}
	
	@Nullable
	public RepositoryEntity find(@NonNull RepositoryType type, @NonNull String name) throws SqlException {
		return this.lookup.find(type.id(), name);
	}
	
	/**
	 * Finds the repository of the path of a request.<br>
	 *
	 * @throws HttpError 404 if there is none
	 */
	@NonNull
	public RepositoryEntity require(@NonNull String type, @NonNull String name) throws SqlException {
		RepositoryEntity repository = this.lookup.find(type, name);
		if (repository == null) {
			throw HttpError.notFound("No such repository: " + RepositoryEntity.reference(type, name));
		}
		return repository;
	}
	
	/**
	 * Finds a repository by a reference of a request, see {@link RepositoryLookup#resolve(String)}.<br>
	 */
	@Nullable
	public RepositoryEntity resolve(@NonNull String reference) throws SqlException {
		return this.lookup.resolve(reference);
	}
	
	/**
	 * Finds the repository a host is mapped to, see {@link RepositoryLookup#mapped(String)}.<br>
	 */
	@Nullable
	public RepositoryEntity mapped(@NonNull String reference) throws SqlException {
		return this.lookup.mapped(reference);
	}
	
	/**
	 * The readable form of the repository with the id, see {@link RepositoryLookup#reference(String)}.<br>
	 */
	@NonNull
	public String reference(@NonNull String id) {
		return this.lookup.reference(id);
	}
	
	/**
	 * Creates a repository together with its class and, for a remote repository, its upstream configuration or, for a virtual
	 * repository, its members, all in one transaction.<br>
	 *
	 * @param id The id of the new repository, the upstream configuration already refers to it
	 * @param members The ids of the members in their order
	 */
	@NonNull
	public RepositoryEntity create(@NonNull String id, @NonNull String name, @NonNull RepositoryType type, @NonNull RepositoryClass kind, @Nullable String description, boolean publicRead, boolean allowRedeploy, @NonNull List<String> mutableTags,
								   @Nullable RemoteConfigEntity remote, @NonNull List<String> members) throws SqlException {
		RepositoryEntity repository = new RepositoryEntity(id, name, type.id(), description, publicRead, allowRedeploy, Instant.now(), MutableTags.format(mutableTags));
		this.database.inTransaction(transaction -> {
			transaction.from(REPOSITORIES).insert(repository).execute();
			transaction.from(REPOSITORY_KINDS).insert(new RepositoryKindEntity(id, kind.name())).execute();
			if (remote != null) {
				transaction.from(REMOTE_REPOSITORIES).insert(normalize(remote)).execute();
			}
			long position = 0;
			for (String member : members) {
				transaction.from(VIRTUAL_MEMBERS).insert(new VirtualMemberEntity(id, member, position++)).execute();
			}
			return null;
		});
		this.lookup.evict();
		this.kinds.remove(id);
		return repository;
	}
	
	@NonNull
	public RepositoryEntity create(@NonNull String name, @NonNull RepositoryType type, @Nullable String description, boolean publicRead, boolean allowRedeploy) throws SqlException {
		return this.create(UUID.randomUUID().toString(), name, type, RepositoryClass.LOCAL, description, publicRead, allowRedeploy, List.of(), null, List.of());
	}
	
	/**
	 * Stores the class of the repositories created before classes were stored, derived from their remote configuration and members.<br>
	 *
	 * @return The number of repositories whose class was stored
	 */
	public int backfillKinds() throws SqlException {
		Set<String> known = new HashSet<>(this.database.from(REPOSITORY_KINDS).select(KIND_REPOSITORY).fetch());
		int stored = 0;
		for (RepositoryEntity repository : this.list()) {
			if (known.contains(repository.id())) {
				continue;
			}
			RepositoryClass kind;
			if (this.database.from(REMOTE_REPOSITORIES).select().where(Sql.equalTo(REMOTE_REPOSITORY, repository.id())).exists()) {
				kind = RepositoryClass.REMOTE;
			} else if (this.database.from(VIRTUAL_MEMBERS).select().where(Sql.equalTo(VIRTUAL_REPOSITORY, repository.id())).exists()) {
				kind = RepositoryClass.VIRTUAL;
			} else {
				kind = RepositoryClass.LOCAL;
			}
			this.database.from(REPOSITORY_KINDS).insert(new RepositoryKindEntity(repository.id(), kind.name())).execute();
			stored++;
		}
		this.kinds.clear();
		return stored;
	}
	
	/**
	 * Applies an update in one transaction: the general settings, and the upstream configuration or the members if given.<br>
	 *
	 * @param mutableTags The validated mutable tag patterns, null to keep them, empty to remove them
	 */
	public void update(@NonNull String id, @Nullable String description, @Nullable Boolean publicRead, @Nullable Boolean allowRedeploy, @Nullable List<String> mutableTags,
					   @Nullable RemoteConfigEntity remote, @Nullable List<String> members) throws SqlException {
		this.database.inTransaction(transaction -> {
			if (description != null || publicRead != null || allowRedeploy != null || mutableTags != null) {
				var update = transaction.from(REPOSITORIES).update();
				if (description != null) {
					update = update.set(REPOSITORY_DESCRIPTION, description);
				}
				if (publicRead != null) {
					update = update.set(REPOSITORY_PUBLIC_READ, publicRead);
				}
				if (allowRedeploy != null) {
					update = update.set(REPOSITORY_ALLOW_REDEPLOY, allowRedeploy);
				}
				if (mutableTags != null) {
					update = update.set(REPOSITORY_MUTABLE_TAGS, MutableTags.format(mutableTags));
				}
				update.where(Sql.equalTo(REPOSITORY_ID, id)).execute();
			}
			if (remote != null) {
				RemoteConfigEntity stored = transaction.from(REMOTE_REPOSITORIES).select().where(Sql.equalTo(REMOTE_REPOSITORY, id)).fetchOneOrNull();
				RemoteConfigEntity normalized = normalize(remote);
				// The documents of another upstream link other artifacts, they are fetched again from the new upstream
				if (stored == null || !stored.url().equals(normalized.url())) {
					transaction.from(REMOTE_METADATA).delete().where(Sql.equalTo(METADATA_REPOSITORY, id)).execute();
				}
				transaction.from(REMOTE_REPOSITORIES).delete().where(Sql.equalTo(REMOTE_REPOSITORY, id)).execute();
				transaction.from(REMOTE_REPOSITORIES).insert(normalized).execute();
			}
			if (members != null) {
				transaction.from(VIRTUAL_MEMBERS).delete().where(Sql.equalTo(VIRTUAL_REPOSITORY, id)).execute();
				long position = 0;
				for (String member : members) {
					transaction.from(VIRTUAL_MEMBERS).insert(new VirtualMemberEntity(id, member, position++)).execute();
				}
			}
			return null;
		});
		this.lookup.evict();
	}
	
	public void update(@NonNull String id, @Nullable String description, @Nullable Boolean publicRead, @Nullable Boolean allowRedeploy) throws SqlException {
		if (description == null && publicRead == null && allowRedeploy == null) {
			return;
		}
		var update = this.database.from(REPOSITORIES).update();
		if (description != null) {
			update = update.set(REPOSITORY_DESCRIPTION, description);
		}
		if (publicRead != null) {
			update = update.set(REPOSITORY_PUBLIC_READ, publicRead);
		}
		if (allowRedeploy != null) {
			update = update.set(REPOSITORY_ALLOW_REDEPLOY, allowRedeploy);
		}
		update.where(Sql.equalTo(REPOSITORY_ID, id)).execute();
		this.lookup.evict();
	}
	
	public void delete(@NonNull String id) throws SqlException {
		this.artifactService.transaction(work -> this.delete(work, id));
		this.evict(id);
	}
	
	/**
	 * Deletes a repository with its content and everything that refers to it in the transaction of the work, e.g. the replace of an import.<br>
	 * The caller drops the cached values with {@link #evict(String)} once the transaction was committed.<br>
	 *
	 * @return The number of deleted repositories
	 */
	public int delete(@NonNull UnitOfWork work, @NonNull String id) throws SqlException {
		return this.delete(work, id, null, false);
	}
	
	/**
	 * Deletes a repository that an import replaces with the one of the same type and name of an archive, in the transaction of the import.<br>
	 * What refers to the repository from outside the archive is kept, because the import writes the repository again under the same id:
	 * its membership in the virtual repositories the import does not write, the webhooks scoped to it and its grants unless the import brings grants of its own.<br>
	 *
	 * @param imported The repositories the import writes, their rows come from the archive
	 * @param keepGrants Whether the grants of the repository are kept
	 * @return The number of deleted repositories
	 */
	public int deleteReplaced(@NonNull UnitOfWork work, @NonNull String id, @NonNull Collection<String> imported, boolean keepGrants) throws SqlException {
		return this.delete(work, id, imported, keepGrants);
	}
	
	/**
	 * @param imported The repositories an import writes if the references from outside of it are kept, null to delete every reference
	 */
	private int delete(@NonNull UnitOfWork work, @NonNull String id, @Nullable Collection<String> imported, boolean keepGrants) throws SqlException {
		work.removed(work.sql().from(FILES).select().where(Sql.equalTo(FILE_REPOSITORY, id)).fetch());
		work.sql().from(FILES).delete().where(Sql.equalTo(FILE_REPOSITORY, id)).execute();
		work.sql().from(PACKAGE_VERSIONS).delete().where(Sql.equalTo(VERSION_REPOSITORY, id)).execute();
		work.sql().from(DIST_TAGS).delete().where(Sql.equalTo(TAG_REPOSITORY, id)).execute();
		if (!keepGrants) {
			work.sql().from(GRANTS).delete().where(Sql.equalTo(GRANT_REPOSITORY, id)).execute();
		}
		work.sql().from(REMOTE_REPOSITORIES).delete().where(Sql.equalTo(REMOTE_REPOSITORY, id)).execute();
		work.sql().from(REMOTE_METADATA).delete().where(Sql.equalTo(METADATA_REPOSITORY, id)).execute();
		// Remove the repository both as a virtual repository and as a member of other virtual repositories
		if (imported == null) {
			work.sql().from(VIRTUAL_MEMBERS).delete().where(SqlCondition.anyOf(Sql.equalTo(VIRTUAL_REPOSITORY, id), Sql.equalTo(VIRTUAL_MEMBER, id))).execute();
		} else {
			work.sql().from(VIRTUAL_MEMBERS).delete().where(Sql.equalTo(VIRTUAL_REPOSITORY, id)).execute();
			for (String repository : imported) {
				work.sql().from(VIRTUAL_MEMBERS).delete().where(SqlCondition.allOf(Sql.equalTo(VIRTUAL_REPOSITORY, repository), Sql.equalTo(VIRTUAL_MEMBER, id))).execute();
			}
		}
		work.sql().from(REPOSITORY_KINDS).delete().where(Sql.equalTo(KIND_REPOSITORY, id)).execute();
		// Settings, statistics and documents would otherwise be left without a repository
		this.settings.delete(work.sql(), id);
		this.downloads.delete(work.sql(), id);
		this.documents.delete(work.sql(), id);
		this.signatures.delete(work.sql(), id);
		IntegrityService.delete(work.sql(), id);
		VulnerabilityService.delete(work.sql(), id);
		if (imported != null) {
			return work.sql().from(REPOSITORIES).delete().where(Sql.equalTo(REPOSITORY_ID, id)).execute();
		}
		// Webhooks scoped to the repository would otherwise be left without a repository
		for (String webhook : work.sql().from(WEBHOOKS).select(WEBHOOK_ID).where(Sql.equalTo(WEBHOOK_REPOSITORY, id)).fetch()) {
			work.sql().from(WEBHOOK_DELIVERIES).delete().where(Sql.equalTo(DELIVERY_WEBHOOK, webhook)).execute();
		}
		work.sql().from(WEBHOOKS).delete().where(Sql.equalTo(WEBHOOK_REPOSITORY, id)).execute();
		return work.sql().from(REPOSITORIES).delete().where(Sql.equalTo(REPOSITORY_ID, id)).execute();
	}
	
	/**
	 * Drops the cached values of a repository, after its rows were changed outside of this service, e.g. by an import.<br>
	 */
	public void evict(@NonNull String id) {
		this.lookup.evict();
		this.kinds.remove(id);
		this.settings.evict(id);
		this.signatures.evict(id);
	}
	
	//region Remote (proxy) repositories
	@Nullable
	public RemoteConfigEntity remoteConfig(@NonNull String id) throws SqlException {
		RemoteConfigEntity stored = this.database.from(REMOTE_REPOSITORIES).select().where(Sql.equalTo(REMOTE_REPOSITORY, id)).fetchOneOrNull();
		return stored == null ? null : new RemoteConfigEntity(stored.repository(), stored.url(), stored.cacheEnabled(), stored.username(), this.credentials.open(stored.password()), stored.upstreamKey());
	}
	
	/**
	 * Returns a metadata document a remote repository fetched from its upstream.<br>
	 */
	@Nullable
	public RemoteMetadataEntity remoteMetadata(@NonNull String id, @NonNull String key) throws SqlException {
		return this.database.from(REMOTE_METADATA).select().where(SqlCondition.allOf(Sql.equalTo(METADATA_REPOSITORY, id), Sql.equalTo(METADATA_KEY, key))).fetchOneOrNull();
	}
	
	/**
	 * Stores a metadata document of a remote repository, replacing the stored one. A concurrent store of the same document is not an error,
	 * both fetched the current upstream document.<br>
	 */
	public void storeRemoteMetadata(@NonNull RemoteMetadataEntity metadata) throws SqlException {
		SqlCondition condition = SqlCondition.allOf(Sql.equalTo(METADATA_REPOSITORY, metadata.repository()), Sql.equalTo(METADATA_KEY, metadata.key()));
		this.database.inTransaction(transaction -> {
			transaction.from(REMOTE_METADATA).delete().where(condition).execute();
			transaction.from(REMOTE_METADATA).insert(metadata, METADATA_REPOSITORY, METADATA_KEY).execute();
			return null;
		});
	}
	
	/**
	 * Returns the keys of the metadata documents of a remote repository that start with the prefix.<br>
	 */
	@NonNull
	public List<String> remoteMetadataKeys(@NonNull String id, @NonNull String prefix) throws SqlException {
		return this.database.from(REMOTE_METADATA).select(METADATA_KEY).where(SqlCondition.allOf(Sql.equalTo(METADATA_REPOSITORY, id), Conditions.startsWith(METADATA_KEY, prefix))).fetch();
	}
	
	/**
	 * Marks a stored metadata document as fetched now, after the upstream confirmed with {@code 304 Not Modified} that it did not change.<br>
	 */
	public void touchRemoteMetadata(@NonNull String id, @NonNull String key) throws SqlException {
		this.database.from(REMOTE_METADATA).update().set(METADATA_FETCHED_AT, Instant.now())
			.where(SqlCondition.allOf(Sql.equalTo(METADATA_REPOSITORY, id), Sql.equalTo(METADATA_KEY, key)))
			.execute();
	}
	
	//endregion
	
	//region Virtual (group) repositories
	@NonNull
	public List<VirtualMemberEntity> virtualMembers(@NonNull String id) throws SqlException {
		return this.database.from(VIRTUAL_MEMBERS).select().where(Sql.equalTo(VIRTUAL_REPOSITORY, id)).orderBy(VIRTUAL_POSITION.ascending()).fetch();
	}
	
	//endregion
	
	/**
	 * Returns whether a repository stores its own artifacts, proxies an upstream or aggregates other repositories.<br>
	 * The class is stored when the repository is created and cached, it never changes.<br>
	 */
	@NonNull
	public RepositoryClass classOf(@NonNull String id) throws SqlException {
		RepositoryClass cached = this.kinds.get(id);
		if (cached != null) {
			return cached;
		}
		String stored = this.database.from(REPOSITORY_KINDS).select(KIND_KIND).where(Sql.equalTo(KIND_REPOSITORY, id)).fetchOneOrNull();
		RepositoryClass kind = stored == null ? RepositoryClass.LOCAL : RepositoryClass.valueOf(stored);
		if (stored != null && this.kinds.size() < MAX_CACHE_ENTRIES) {
			this.kinds.put(id, kind);
		}
		return kind;
	}
}
