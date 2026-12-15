package net.luis.artifactory.signing;

import net.luis.artifactory.database.Conditions;
import net.luis.artifactory.database.SqlErrors;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.GeneratedSignatureEntity;
import net.luis.artifactory.database.entity.SignatureCheckEntity;
import net.luis.artifactory.repository.OpenPgpVerifier;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.repository.SigningKey;
import net.luis.artifactory.settings.RepositorySettingsService;
import net.luis.artifactory.settings.Setting;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.util.Json;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.SqlProvider;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.*;

import static net.luis.artifactory.database.Tables.*;

/**
 * Creates the signatures of repositories that sign their artifacts and keeps the verification results of uploaded signatures.<br>
 * <p>
 *     Both are computed on first use and stored, like the documents of a version: a signature is created on the first request of an {@code .asc},
 *     a file is verified when its signature or the file arrives, on the first view of its status and on the first download if the repository requires signatures.
 *     Every stored result carries the hash of what it depends on (the content, the signatures and the trusted keys of the repository),
 *     so a result is verified again once one of them changed instead of being invalidated by every change.
 * </p>
 */
public class SignatureService {
	
	/**
	 * Whether a local Maven repository signs the artifacts that were uploaded without a signature.<br>
	 */
	public static final Setting<Boolean> SIGN = Setting.flag("signing.enabled", "Signatures", "Sign artifacts",
		"Serve a detached OpenPGP signature (.asc) made with the Maven signing key of the server for every artifact that was uploaded without one", false);
	/**
	 * What a repository does with the signatures of uploads.<br>
	 */
	public static final Setting<String> POLICY = Setting.choice("signatures.policy", "Signatures", "Signature policy",
		"off: signatures are not verified, verify: uploads are verified against the trusted keys and the result is shown, " +
			"require: only files with a valid signature of a trusted key are accepted and served", Policy.OFF.id(), List.of(Policy.OFF.id(), Policy.VERIFY.id(), Policy.REQUIRE.id()));
	/**
	 * The most files whose stored results are read by their paths, see {@link #checkAll}.<br>
	 */
	private static final int MAX_LISTED_PATHS = 1000;
	private final SqlDatabase database;
	private final RepositorySettingsService repositorySettings;
	private final TrustedKeyService trustedKeys;
	private final BlobStore blobStore;
	
	public SignatureService(@NonNull SqlDatabase database, @NonNull RepositorySettingsService repositorySettings, @NonNull TrustedKeyService trustedKeys, @NonNull BlobStore blobStore) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.repositorySettings = Objects.requireNonNull(repositorySettings, "Repository settings must not be null");
		this.trustedKeys = Objects.requireNonNull(trustedKeys, "Trusted keys must not be null");
		this.blobStore = Objects.requireNonNull(blobStore, "Blob store must not be null");
		repositorySettings.register(SIGN, (type, kind) -> RepositoryType.MAVEN.id().equals(type) && kind == RepositoryClass.LOCAL);
		repositorySettings.register(POLICY, SignatureService::supportsPolicy);
	}
	
	/**
	 * Maven and PyPI verify the detached signatures of uploads, so only local repositories have the policy,
	 * OCI verifies the signatures of manifests, which works for cached and proxied manifests as well.<br>
	 */
	public static boolean supportsPolicy(@NonNull String type, @NonNull RepositoryClass kind) {
		return switch (Objects.requireNonNullElse(RepositoryType.byId(type), RepositoryType.GENERIC)) {
			case MAVEN, PYPI -> kind == RepositoryClass.LOCAL;
			case OCI -> true;
			default -> false;
		};
	}
	
	/**
	 * The trusted key kinds of a repository type: OpenPGP keys for Maven and PyPI, cosign public keys and Notation certificates for OCI.<br>
	 */
	@NonNull
	public static Set<String> keyKinds(@NonNull String type) {
		return switch (Objects.requireNonNullElse(RepositoryType.byId(type), RepositoryType.GENERIC)) {
			case MAVEN, PYPI -> Set.of(TrustedKey.OPENPGP);
			case OCI -> Set.of(TrustedKey.COSIGN, TrustedKey.X509);
			default -> Set.of();
		};
	}
	
	@NonNull
	public TrustedKeyService trustedKeys() {
		return this.trustedKeys;
	}
	
	@NonNull
	public Policy policy(@NonNull String repository) throws SqlException {
		return Policy.byId(this.repositorySettings.get(repository, POLICY));
	}
	
	public boolean signs(@NonNull String repository) throws SqlException {
		return Boolean.TRUE.equals(this.repositorySettings.get(repository, SIGN));
	}
	
	//region Generated signatures
	
	/**
	 * Returns the signature of a stored file made by the key of the server, the stored one if the content and the key did not change, otherwise a new one.<br>
	 * The signature is dated at the creation of the file, so an RSA key signs the same content at the same time with the same signature,
	 * also when the stored signature was lost.<br>
	 */
	@NonNull
	public String generatedSignature(@NonNull FileEntity file, @NonNull SigningKey key) throws SqlException {
		SqlCondition condition = SqlCondition.allOf(Sql.equalTo(GENERATED_REPOSITORY, file.repository()), Sql.equalTo(GENERATED_PATH, file.path()));
		GeneratedSignatureEntity stored = this.database.from(GENERATED_SIGNATURES).select().where(condition).fetchOneOrNull();
		String fingerprint = key.signingFingerprint();
		if (stored != null && stored.sha256().equals(file.sha256()) && stored.fingerprint().equals(fingerprint)) {
			return stored.signature();
		}
		String signature;
		try (InputStream input = this.blobStore.open(file.sha256())) {
			signature = key.detachedSignature(input, file.createdAt());
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + file.path() + " to sign it", e);
		}
		GeneratedSignatureEntity entity = new GeneratedSignatureEntity(file.repository(), file.path(), file.sha256(), fingerprint, signature, Instant.now());
		try {
			this.database.inTransaction(transaction -> {
				transaction.from(GENERATED_SIGNATURES).delete().where(condition).execute();
				return transaction.from(GENERATED_SIGNATURES).insert(entity).execute();
			});
		} catch (SqlException e) {
			// A concurrent request signed the same file first, its signature is as valid as this one
			if (!SqlErrors.isUniqueViolation(e)) {
				throw e;
			}
			GeneratedSignatureEntity concurrent = this.database.from(GENERATED_SIGNATURES).select().where(condition).fetchOneOrNull();
			if (concurrent != null && concurrent.sha256().equals(file.sha256())) {
				return concurrent.signature();
			}
		}
		return signature;
	}
	//endregion
	
	//region Verification
	
	/**
	 * Returns the stored result of a file if its state did not change, otherwise verifies it again and stores the result.<br>
	 *
	 * @param path The path of the file or manifest the result belongs to
	 * @param state The hash of everything the result depends on except the trusted keys, which are added here
	 * @param verification Verifies the file with the trusted keys of the repository
	 */
	@NonNull
	public SignatureCheck check(@NonNull String repository, @NonNull String path, @NonNull String state, @NonNull Verification verification) throws Exception {
		TrustedKeyService.KeySet keys = this.trustedKeys.keys(repository);
		String combined = BlobStore.sha256Hex(state + "\n" + keys.hash());
		SqlCondition condition = SqlCondition.allOf(Sql.equalTo(CHECK_REPOSITORY, repository), Sql.equalTo(CHECK_PATH, path));
		SignatureCheckEntity stored = this.database.from(SIGNATURE_CHECKS).select().where(condition).fetchOneOrNull();
		if (stored != null && stored.state().equals(combined)) {
			SignatureCheck parsed = parse(stored.result());
			if (parsed != null) {
				return parsed;
			}
		}
		SignatureCheck check = verification.verify(keys);
		SignatureCheckEntity entity = new SignatureCheckEntity(repository, path, combined, check.status(), Json.write(check), check.checkedAt());
		try {
			this.database.inTransaction(transaction -> {
				transaction.from(SIGNATURE_CHECKS).delete().where(condition).execute();
				return transaction.from(SIGNATURE_CHECKS).insert(entity).execute();
			});
		} catch (SqlException e) {
			// A concurrent request verified the same file first, with the same result
			if (!SqlErrors.isUniqueViolation(e)) {
				throw e;
			}
		}
		return check;
	}
	
	/**
	 * Verifies a file with a detached OpenPGP signature, the signature of a Maven {@code .asc} or a PyPI {@code gpg_signature}.<br>
	 *
	 * @param signature The signature, null if the file is unsigned
	 * @param reference Where the signature is stored, the path of the {@code .asc} file, null if it is stored with the file
	 */
	@NonNull
	public SignatureCheck checkDetached(@NonNull FileEntity file, byte @Nullable [] signature, @Nullable String reference) throws SqlException {
		String state = file.sha256() + "\n" + (signature == null ? "-" : TrustedKey.sha256Hex(signature));
		try {
			return this.check(file.repository(), file.path(), state, keys -> {
				if (signature == null) {
					return SignatureCheck.of(List.of());
				}
				try (InputStream input = this.blobStore.open(file.sha256())) {
					return SignatureCheck.of(List.of(OpenPgpVerifier.verifyArtifact(input, signature, keys.openPgp()).withReference(reference)));
				}
			});
		} catch (SqlException | RuntimeException e) {
			throw e;
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read " + file.path() + " to verify its signature", e);
		} catch (Exception e) {
			throw new IllegalStateException(e);
		}
	}
	
	/**
	 * Verifies a detached signature of content that is not stored yet, an upload that is checked before anything is stored, without storing the result.<br>
	 */
	public SignatureCheck.@NonNull Signature verifyDetached(@NonNull String repository, @NonNull String sha256, byte @NonNull [] signature) throws SqlException {
		try (InputStream input = this.blobStore.open(sha256)) {
			return OpenPgpVerifier.verifyArtifact(input, signature, this.trustedKeys.keys(repository).openPgp());
		} catch (IOException e) {
			throw new UncheckedIOException("Failed to read the upload to verify its signature", e);
		}
	}
	
	@Nullable
	private static SignatureCheck parse(@NonNull String result) {
		try {
			return Json.MAPPER.readValue(result, SignatureCheck.class);
		} catch (JacksonException e) {
			return null;
		}
	}
	
	/**
	 * Verifies several files with detached signatures, the stored results of the files are read with one query,
	 * and only a file whose state changed is verified again, e.g. to filter the versions of generated metadata.<br>
	 * Up to {@value #MAX_LISTED_PATHS} files the results are read by their paths, so a few files of a large repository (the files of one project) do not read
	 * the results of the whole repository, more files read every result below the prefix instead of a query with that many parameters.<br>
	 *
	 * @param prefix A prefix of the paths of all files, it limits the stored results that are read for many files
	 * @return The results by path of the file
	 */
	@NonNull
	public Map<String, SignatureCheck> checkAll(@NonNull String repository, @NonNull String prefix, @NonNull List<Detached> files) throws SqlException {
		if (files.isEmpty()) {
			return new HashMap<>();
		}
		Map<String, SignatureCheckEntity> stored = new HashMap<>();
		SqlCondition condition;
		if (files.size() <= MAX_LISTED_PATHS) {
			condition = SqlCondition.allOf(Sql.equalTo(CHECK_REPOSITORY, repository), Sql.in(CHECK_PATH, files.stream().map(file -> file.file().path()).distinct().toArray(String[]::new)));
		} else {
			condition = prefix.isEmpty() ? Sql.equalTo(CHECK_REPOSITORY, repository) : SqlCondition.allOf(Sql.equalTo(CHECK_REPOSITORY, repository), Conditions.startsWith(CHECK_PATH, prefix));
		}
		for (SignatureCheckEntity entity : this.database.from(SIGNATURE_CHECKS).select().where(condition).fetch()) {
			stored.put(entity.path(), entity);
		}
		String keys = this.trustedKeys.keys(repository).hash();
		Map<String, SignatureCheck> result = new HashMap<>();
		for (Detached file : files) {
			String state = BlobStore.sha256Hex(file.file().sha256() + "\n" + (file.signatureSha256() == null ? "-" : file.signatureSha256()) + "\n" + keys);
			SignatureCheckEntity entity = stored.get(file.file().path());
			SignatureCheck check = entity != null && entity.state().equals(state) ? parse(entity.result()) : null;
			result.put(file.file().path(), check != null ? check : this.checkDetached(file.file(), file.signature().read(), file.reference()));
		}
		return result;
	}
	
	/**
	 * A file with its detached signature for {@link #checkAll}.<br>
	 *
	 * @param signatureSha256 The SHA-256 of the signature, null if the file is unsigned
	 * @param signature Reads the signature, only called if the file has to be verified again
	 * @param reference Where the signature is stored, null if it is stored with the file
	 */
	public record Detached(@NonNull FileEntity file, @Nullable String signatureSha256, @NonNull SignatureReader signature, @Nullable String reference) {}
	
	/**
	 * Reads a signature.<br>
	 */
	@FunctionalInterface
	public interface SignatureReader {
		
		byte @Nullable [] read() throws SqlException;
	}
	//endregion
	
	/**
	 * Deletes the signatures and results of deleted files, run by the maintenance job.<br>
	 * A file published again gets its signature and its result again on first use.<br>
	 *
	 * @return The number of deleted rows
	 */
	public int prune() throws SqlException {
		int deleted = 0;
		var signatures = this.database.from(GENERATED_SIGNATURES).select(GENERATED_REPOSITORY, GENERATED_PATH)
			.leftJoin(FILES, SqlCondition.allOf(Sql.equalTo(FILE_REPOSITORY, GENERATED_REPOSITORY), Sql.equalTo(FILE_PATH, GENERATED_PATH)))
			.where(Sql.isNull(FILE_PATH)).fetch();
		for (var row : signatures) {
			deleted += this.database.from(GENERATED_SIGNATURES).delete().where(SqlCondition.allOf(Sql.equalTo(GENERATED_REPOSITORY, row.first()), Sql.equalTo(GENERATED_PATH, row.second()))).execute();
		}
		var checks = this.database.from(SIGNATURE_CHECKS).select(CHECK_REPOSITORY, CHECK_PATH)
			.leftJoin(FILES, SqlCondition.allOf(Sql.equalTo(FILE_REPOSITORY, CHECK_REPOSITORY), Sql.equalTo(FILE_PATH, CHECK_PATH)))
			.where(Sql.isNull(FILE_PATH)).fetch();
		for (var row : checks) {
			deleted += this.database.from(SIGNATURE_CHECKS).delete().where(SqlCondition.allOf(Sql.equalTo(CHECK_REPOSITORY, row.first()), Sql.equalTo(CHECK_PATH, row.second()))).execute();
		}
		return deleted;
	}
	
	/**
	 * Deletes the signatures, results and trusted keys of a repository, in the transaction that deletes the repository.<br>
	 */
	public void delete(@NonNull SqlProvider sql, @NonNull String repository) throws SqlException {
		sql.from(GENERATED_SIGNATURES).delete().where(Sql.equalTo(GENERATED_REPOSITORY, repository)).execute();
		sql.from(SIGNATURE_CHECKS).delete().where(Sql.equalTo(CHECK_REPOSITORY, repository)).execute();
		this.trustedKeys.delete(sql, repository);
	}
	
	public void evict(@NonNull String repository) {
		this.trustedKeys.evict(repository);
	}
	
	/**
	 * Verifies a file with the trusted keys of its repository.<br>
	 */
	@FunctionalInterface
	public interface Verification {
		
		@NonNull
		SignatureCheck verify(TrustedKeyService.@NonNull KeySet keys) throws Exception;
	}
	
	/**
	 * What a repository does with the signatures of uploads.<br>
	 */
	public enum Policy {
		
		OFF("off"), VERIFY("verify"), REQUIRE("require");
		
		private final String id;
		
		Policy(@NonNull String id) {
			this.id = id;
		}
		
		@NonNull
		public static Policy byId(@Nullable String id) {
			for (Policy policy : values()) {
				if (policy.id.equals(id)) {
					return policy;
				}
			}
			return OFF;
		}
		
		@NonNull
		public String id() {
			return this.id;
		}
	}
}
