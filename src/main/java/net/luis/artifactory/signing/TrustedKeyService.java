package net.luis.artifactory.signing;

import net.luis.artifactory.database.entity.TrustedKeyEntity;
import net.luis.artifactory.repository.OpenPgpVerifier;
import net.luis.artifactory.storage.BlobStore;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.SqlProvider;
import net.luis.utils.io.database.condition.SqlCondition;
import net.luis.utils.io.database.exception.SqlException;
import org.bouncycastle.openpgp.PGPPublicKeyRing;
import org.bouncycastle.openpgp.PGPPublicKeyRingCollection;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static net.luis.artifactory.database.Tables.*;

/**
 * The public keys and certificates each repository trusts for the verification of uploaded signatures, managed by administrators.<br>
 * The parsed keys of a repository are kept in memory until they change, every verification of a file needs them.<br>
 */
public class TrustedKeyService {
	
	private final SqlDatabase database;
	private final Map<String, KeySet> cache = new ConcurrentHashMap<>();
	
	public TrustedKeyService(@NonNull SqlDatabase database) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
	}
	
	@NonNull
	public List<TrustedKeyEntity> list(@NonNull String repository) throws SqlException {
		return this.keys(repository).entities();
	}
	
	/**
	 * Adds keys to a repository, a key the repository already trusts is kept as it is.<br>
	 *
	 * @return The keys that were added
	 */
	@NonNull
	public List<TrustedKeyEntity> add(@NonNull String repository, @NonNull List<TrustedKey> keys, @Nullable String actor) throws SqlException {
		Set<String> existing = new HashSet<>(this.list(repository).stream().map(TrustedKeyEntity::fingerprint).toList());
		List<TrustedKeyEntity> added = new ArrayList<>();
		Instant now = Instant.now();
		for (TrustedKey key : keys) {
			if (existing.add(key.fingerprint())) {
				added.add(new TrustedKeyEntity(repository, key.fingerprint(), key.kind(), key.text(), key.userIds().isEmpty() ? null : String.join("\n", key.userIds()), key.expiresAt(), now, actor));
			}
		}
		if (added.isEmpty()) {
			return added;
		}
		try {
			this.database.inTransaction(transaction -> {
				for (TrustedKeyEntity entity : added) {
					transaction.from(TRUSTED_KEYS).insert(entity).execute();
				}
				return null;
			});
		} finally {
			this.cache.remove(repository);
		}
		return added;
	}
	
	/**
	 * @return Whether the repository trusted the key
	 */
	public boolean remove(@NonNull String repository, @NonNull String fingerprint) throws SqlException {
		try {
			return this.database.from(TRUSTED_KEYS).delete().where(SqlCondition.allOf(Sql.equalTo(TRUSTED_KEY_REPOSITORY, repository), Sql.equalTo(TRUSTED_KEY_FINGERPRINT, fingerprint))).execute() > 0;
		} finally {
			this.cache.remove(repository);
		}
	}
	
	/**
	 * The parsed keys of a repository.<br>
	 */
	@NonNull
	public KeySet keys(@NonNull String repository) throws SqlException {
		KeySet cached = this.cache.get(repository);
		if (cached != null) {
			return cached;
		}
		List<TrustedKeyEntity> entities = this.database.from(TRUSTED_KEYS).select().where(Sql.equalTo(TRUSTED_KEY_REPOSITORY, repository)).fetch().stream()
			.sorted(Comparator.comparing(TrustedKeyEntity::addedAt).thenComparing(TrustedKeyEntity::fingerprint)).toList();
		KeySet keys = KeySet.of(entities);
		this.cache.put(repository, keys);
		return keys;
	}
	
	/**
	 * Deletes the keys of a repository, in the transaction that deletes the repository.<br>
	 */
	public void delete(@NonNull SqlProvider sql, @NonNull String repository) throws SqlException {
		sql.from(TRUSTED_KEYS).delete().where(Sql.equalTo(TRUSTED_KEY_REPOSITORY, repository)).execute();
	}
	
	public void evict(@NonNull String repository) {
		this.cache.remove(repository);
	}
	
	/**
	 * The trusted keys of a repository, parsed for the verification.<br>
	 *
	 * @param entities The stored keys
	 * @param hash The hash of the fingerprints, it changes whenever a key is added or removed, so stored verification results are verified again
	 * @param openPgp The OpenPGP keys, null if there are none
	 * @param publicKeys The PEM public keys of cosign by fingerprint
	 * @param certificates The certificates of Notation by fingerprint
	 */
	public record KeySet(@NonNull List<TrustedKeyEntity> entities, @NonNull String hash, @Nullable PGPPublicKeyRingCollection openPgp,
						 @NonNull Map<String, PublicKey> publicKeys, @NonNull Map<String, X509Certificate> certificates) {
		
		@NonNull
		static KeySet of(@NonNull List<TrustedKeyEntity> entities) {
			StringBuilder state = new StringBuilder();
			entities.stream().map(TrustedKeyEntity::fingerprint).sorted().forEach(fingerprint -> state.append(fingerprint).append('\n'));
			List<PGPPublicKeyRing> rings = new ArrayList<>();
			Map<String, PublicKey> publicKeys = new LinkedHashMap<>();
			Map<String, X509Certificate> certificates = new LinkedHashMap<>();
			for (TrustedKeyEntity entity : entities) {
				try {
					switch (entity.kind()) {
						case TrustedKey.OPENPGP -> OpenPgpVerifier.publicKeys(entity.key()).forEach(rings::add);
						case TrustedKey.COSIGN -> publicKeys.put(entity.fingerprint(), TrustedKey.publicKey(TrustedKey.der(entity.key())));
						case TrustedKey.X509 -> certificates.put(entity.fingerprint(), TrustedKey.certificate(TrustedKey.der(entity.key())));
						default -> {}
					}
				} catch (IllegalArgumentException ignored) {
					// A key was validated when it was added, a key that can not be read any more verifies nothing
				}
			}
			return new KeySet(List.copyOf(entities), BlobStore.sha256Hex(state.toString()), rings.isEmpty() ? null : new PGPPublicKeyRingCollection(rings),
				Collections.unmodifiableMap(publicKeys), Collections.unmodifiableMap(certificates));
		}
	}
}
