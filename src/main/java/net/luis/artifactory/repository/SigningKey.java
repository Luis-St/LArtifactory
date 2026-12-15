package net.luis.artifactory.repository;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.bouncycastle.bcpg.*;
import org.bouncycastle.bcpg.sig.KeyFlags;
import org.bouncycastle.crypto.AsymmetricCipherKeyPair;
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator;
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters;
import org.bouncycastle.openpgp.*;
import org.bouncycastle.openpgp.bc.BcPGPSecretKeyRingCollection;
import org.bouncycastle.openpgp.operator.bc.*;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.io.*;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.*;

/**
 * An OpenPGP key of the server that signs content, the indexes of all Debian repositories or the artifacts of Maven repositories.<br>
 * <p>
 *     APT refuses unsigned repositories unless they are marked {@code trusted=yes}, so every Debian repository is signed.
 *     Maven repositories sign their artifacts if the repository setting asks for it.
 *     Each purpose has a key of its own, read from the environment, or from a file generated into the storage directory on first use.
 * </p>
 */
public final class SigningKey {
	
	private static final Logger LOGGER = LogManager.getLogger(SigningKey.class);
	private final Purpose purpose;
	private final PGPPrivateKey privateKey;
	private final PGPPublicKey signingKey;
	private final PGPPublicKeyRing publicRing;
	
	private SigningKey(@NonNull Purpose purpose, @NonNull PGPPrivateKey privateKey, @NonNull PGPPublicKey signingKey, @NonNull PGPPublicKeyRing publicRing) {
		this.purpose = purpose;
		this.privateKey = privateKey;
		this.signingKey = signingKey;
		this.publicRing = publicRing;
	}
	
	/**
	 * Loads the configured key, or the key stored in the storage directory, which is generated if it does not exist yet.<br>
	 *
	 * @param purpose What the key signs, it names the generated file and the environment variables
	 * @param configured An armored secret key, or the path of a file containing one, null to use the generated key
	 * @param passphrase The passphrase of the configured key, null if it is not protected
	 * @param storagePath The storage directory holding the generated key
	 */
	@NonNull
	public static SigningKey load(@NonNull Purpose purpose, @Nullable String configured, @Nullable String passphrase, @NonNull Path storagePath) {
		try {
			if (configured != null) {
				String armored = configured.strip().startsWith("-----BEGIN") ? configured : Files.readString(Path.of(configured.strip()), StandardCharsets.US_ASCII);
				return parse(purpose, armored, passphrase);
			}
			Path file = storagePath.resolve(purpose.fileName());
			if (Files.exists(file)) {
				return parse(purpose, Files.readString(file, StandardCharsets.US_ASCII), null);
			}
			Files.createDirectories(storagePath);
			String armored = generate(purpose);
			write(file, armored);
			LOGGER.warn("No {} signing key configured, generated one in {}. Back it up, clients have to import a new public key if it changes. " +
				"To keep it in the environment instead, set {} to the content or the path of that file", purpose.label(), file, purpose.keyVariable());
			return parse(purpose, armored, null);
		} catch (IOException | PGPException e) {
			throw new IllegalStateException("Failed to load the " + purpose.label() + " signing key: " + e.getMessage(), e);
		}
	}
	
	/**
	 * Loads the key at startup if it already exists (configured or generated before), so a wrong passphrase or a broken key
	 * stops the start instead of failing every signing request. A key that still has to be generated is generated on first use.<br>
	 *
	 * @return The key, null if it has not been generated yet
	 */
	@Nullable
	public static SigningKey loadExisting(@NonNull Purpose purpose, @Nullable String configured, @Nullable String passphrase, @NonNull Path storagePath) {
		if (configured == null && !Files.exists(storagePath.resolve(purpose.fileName()))) {
			return null;
		}
		return load(purpose, configured, passphrase, storagePath);
	}
	
	/**
	 * Stores the generated key of a restored backup in the storage directory, after checking that it can sign, the file replaces the generated key of this server.<br>
	 *
	 * @param armored The armored secret key without a passphrase, the content of the generated file of the backup
	 * @throws IllegalStateException If the key can not sign or the file can not be written
	 */
	@NonNull
	public static SigningKey restore(@NonNull Purpose purpose, @NonNull String armored, @NonNull Path storagePath) {
		try {
			SigningKey key = parse(purpose, armored, null);
			Files.createDirectories(storagePath);
			write(storagePath.resolve(purpose.fileName()), armored);
			return key;
		} catch (IOException | PGPException e) {
			throw new IllegalStateException("Failed to restore the " + purpose.label() + " signing key: " + e.getMessage(), e);
		}
	}
	
	@NonNull
	private static SigningKey parse(@NonNull Purpose purpose, @NonNull String armored, @Nullable String passphrase) throws IOException, PGPException {
		PGPSecretKeyRingCollection rings;
		try (InputStream input = PGPUtil.getDecoderStream(new ByteArrayInputStream(armored.getBytes(StandardCharsets.US_ASCII)))) {
			rings = new BcPGPSecretKeyRingCollection(input);
		}
		char[] password = passphrase == null ? new char[0] : passphrase.toCharArray();
		for (PGPSecretKeyRing ring : rings) {
			PGPSecretKey selected = null;
			for (PGPSecretKey key : ring) {
				if (!canSign(key)) {
					continue;
				}
				// Like gpg, the newest signing subkey is preferred over the primary key
				if (selected == null || (selected.isMasterKey() && !key.isMasterKey()) || (selected.isMasterKey() == key.isMasterKey() && key.getPublicKey().getCreationTime().after(selected.getPublicKey().getCreationTime()))) {
					selected = key;
				}
			}
			if (selected != null) {
				PGPPrivateKey privateKey;
				try {
					privateKey = selected.extractPrivateKey(new BcPBESecretKeyDecryptorBuilder(new BcPGPDigestCalculatorProvider()).build(password));
				} catch (PGPException e) {
					throw new PGPException("Failed to unlock the " + purpose.label() + " signing key, check " + purpose.passphraseVariable(), e);
				}
				List<PGPPublicKey> publicKeys = new ArrayList<>();
				ring.getPublicKeys().forEachRemaining(publicKeys::add);
				return new SigningKey(purpose, privateKey, selected.getPublicKey(), new PGPPublicKeyRing(publicKeys));
			}
		}
		throw new PGPException("The " + purpose.label() + " signing key contains no usable secret key that can sign (key flag S, not revoked, not expired)");
	}
	
	/**
	 * Checks whether a key may sign data: its algorithm signs, its secret part is present, it is neither revoked nor expired,
	 * and its newest self or binding signature carries the sign flag (keys without flags are judged by their algorithm only).<br>
	 * The algorithm alone is not enough, a certify only primary key with a signing subkey would sign with the wrong key and apt rejects that.<br>
	 */
	private static boolean canSign(@NonNull PGPSecretKey key) {
		PGPPublicKey publicKey = key.getPublicKey();
		if (!key.isSigningKey() || key.isPrivateKeyEmpty() || publicKey.hasRevocation()) {
			return false;
		}
		long validSeconds = publicKey.getValidSeconds();
		if (validSeconds > 0 && publicKey.getCreationTime().toInstant().plusSeconds(validSeconds).isBefore(Instant.now())) {
			return false;
		}
		PGPSignature newest = null;
		Iterator<PGPSignature> signatures = key.isMasterKey() ? publicKey.getSignatures() : publicKey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING);
		while (signatures.hasNext()) {
			PGPSignature signature = signatures.next();
			if (signature.getHashedSubPackets() == null || signature.getHashedSubPackets().getKeyFlags() == 0) {
				continue;
			}
			if (key.isMasterKey() && !signature.isCertification() && signature.getSignatureType() != PGPSignature.DIRECT_KEY) {
				continue;
			}
			if (newest == null || signature.getCreationTime().after(newest.getCreationTime())) {
				newest = signature;
			}
		}
		return newest == null || (newest.getHashedSubPackets().getKeyFlags() & KeyFlags.SIGN_DATA) != 0;
	}
	
	/**
	 * Generates an RSA 3072 key that can sign and certify, without passphrase, armored.<br>
	 */
	@NonNull
	private static String generate(@NonNull Purpose purpose) throws IOException, PGPException {
		RSAKeyPairGenerator generator = new RSAKeyPairGenerator();
		generator.init(new RSAKeyGenerationParameters(BigInteger.valueOf(0x10001), new SecureRandom(), 3072, 80));
		AsymmetricCipherKeyPair pair = generator.generateKeyPair();
		PGPKeyPair keyPair = new BcPGPKeyPair(PublicKeyPacket.VERSION_4, PublicKeyAlgorithmTags.RSA_GENERAL, pair, new Date());
		
		PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
		hashed.setKeyFlags(false, KeyFlags.SIGN_DATA | KeyFlags.CERTIFY_OTHER);
		hashed.setPreferredHashAlgorithms(false, new int[] { HashAlgorithmTags.SHA512, HashAlgorithmTags.SHA256 });
		hashed.setIssuerFingerprint(false, keyPair.getPublicKey());
		PGPKeyRingGenerator ringGenerator = new PGPKeyRingGenerator(
			PGPSignature.POSITIVE_CERTIFICATION, keyPair, purpose.userId(),
			new BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1), hashed.generate(), null,
			new BcPGPContentSignerBuilder(PublicKeyAlgorithmTags.RSA_GENERAL, HashAlgorithmTags.SHA512), null
		);
		ByteArrayOutputStream output = new ByteArrayOutputStream();
		try (ArmoredOutputStream armored = new ArmoredOutputStream(output)) {
			ringGenerator.generateSecretKeyRing().encode(armored);
		}
		return output.toString(StandardCharsets.US_ASCII);
	}
	
	/**
	 * Writes the key to a temporary file readable only by the owner and moves it into place,
	 * so a crash while writing never leaves a half written key that breaks every later start.<br>
	 */
	private static void write(@NonNull Path file, @NonNull String content) throws IOException {
		Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
		Files.deleteIfExists(temporary);
		if (file.getFileSystem().supportedFileAttributeViews().contains("posix")) {
			Files.createFile(temporary, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
			Files.writeString(temporary, content, StandardCharsets.US_ASCII, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE);
		} else {
			Files.writeString(temporary, content, StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
		}
		Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE);
	}
	
	private static void escapeLine(@NonNull StringBuilder builder, @NonNull String line) {
		// Dash escaping of the cleartext signature framework (RFC 4880 7.1)
		if (line.startsWith("-")) {
			builder.append("- ");
		}
		builder.append(line).append('\n');
	}
	
	@NonNull
	private static String stripTrailingWhitespace(@NonNull String line) {
		int end = line.length();
		while (end > 0 && (line.charAt(end - 1) == ' ' || line.charAt(end - 1) == '\t' || line.charAt(end - 1) == '\r')) {
			end--;
		}
		return line.substring(0, end);
	}
	
	@NonNull
	public Purpose purpose() {
		return this.purpose;
	}
	
	/**
	 * The fingerprint of the primary key, hex in upper case, as {@code gpg --fingerprint} shows it without spaces.<br>
	 */
	@NonNull
	public String fingerprint() {
		return HexFormat.of().withUpperCase().formatHex(this.publicRing.getPublicKey().getFingerprint());
	}
	
	/**
	 * The fingerprint of the key that signs, the primary key or a signing subkey.<br>
	 */
	@NonNull
	public String signingFingerprint() {
		return HexFormat.of().withUpperCase().formatHex(this.signingKey.getFingerprint());
	}
	
	@NonNull
	public List<String> userIds() {
		List<String> userIds = new ArrayList<>();
		this.publicRing.getPublicKey().getUserIDs().forEachRemaining(userIds::add);
		return userIds;
	}
	
	/**
	 * The creation time of the signing key, a signature must not be older than it.<br>
	 */
	@NonNull
	public Instant createdAt() {
		return this.signingKey.getCreationTime().toInstant();
	}
	
	/**
	 * Returns the public key, armored, for clients to import into their keyring.<br>
	 */
	@NonNull
	public String armoredPublicKey() {
		try {
			ByteArrayOutputStream output = new ByteArrayOutputStream();
			try (ArmoredOutputStream armored = new ArmoredOutputStream(output)) {
				this.publicRing.encode(armored, true);
			}
			return output.toString(StandardCharsets.US_ASCII);
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}
	
	/**
	 * Creates a detached armored signature of the data ({@code Release.gpg}, the {@code .asc} of a Maven artifact).<br>
	 *
	 * @param time The creation time of the signature, makes the signature a function of the signed content
	 */
	@NonNull
	public String detachedSignature(byte @NonNull [] data, @NonNull Instant time) {
		PGPSignatureGenerator generator = this.generator(PGPSignature.BINARY_DOCUMENT, time);
		generator.update(data);
		return this.armor(generator);
	}
	
	/**
	 * Creates a detached armored signature of a stream, a large artifact is signed without reading it into memory.<br>
	 *
	 * @param time The creation time of the signature, the same content signed at the same time by an RSA key gives the same signature
	 */
	@NonNull
	public String detachedSignature(@NonNull InputStream data, @NonNull Instant time) throws IOException {
		PGPSignatureGenerator generator = this.generator(PGPSignature.BINARY_DOCUMENT, time);
		byte[] buffer = new byte[64 * 1024];
		int read;
		while ((read = data.read(buffer)) >= 0) {
			generator.update(buffer, 0, read);
		}
		return this.armor(generator);
	}
	
	/**
	 * Creates a cleartext signed document ({@code InRelease}).<br>
	 */
	@NonNull
	public String clearSign(@NonNull String text, @NonNull Instant time) {
		PGPSignatureGenerator generator = this.generator(PGPSignature.CANONICAL_TEXT_DOCUMENT, time);
		List<String> lines = new ArrayList<>(Arrays.asList(text.split("\n", -1)));
		// The line ending of the last line belongs to the framework, not to the signed text
		if (!lines.isEmpty() && lines.getLast().isEmpty()) {
			lines.removeLast();
		}
		StringBuilder builder = new StringBuilder("-----BEGIN PGP SIGNED MESSAGE-----\nHash: SHA512\n\n");
		for (int i = 0; i < lines.size(); i++) {
			String line = stripTrailingWhitespace(lines.get(i));
			if (i > 0) {
				generator.update("\r\n".getBytes(StandardCharsets.UTF_8));
			}
			generator.update(line.getBytes(StandardCharsets.UTF_8));
			escapeLine(builder, line);
		}
		builder.append(this.armor(generator));
		return builder.toString();
	}
	
	@NonNull
	private PGPSignatureGenerator generator(int type, @NonNull Instant time) {
		try {
			PGPSignatureGenerator generator = new PGPSignatureGenerator(new BcPGPContentSignerBuilder(this.signingKey.getAlgorithm(), HashAlgorithmTags.SHA512), this.signingKey);
			generator.init(type, this.privateKey);
			PGPSignatureSubpacketGenerator hashed = new PGPSignatureSubpacketGenerator();
			// A signature older than its key is rejected by gpgv, so it is never dated before the key was created
			Instant created = time.isBefore(this.createdAt()) ? this.createdAt() : time;
			hashed.setSignatureCreationTime(false, Date.from(created));
			hashed.setIssuerFingerprint(false, this.signingKey);
			generator.setHashedSubpackets(hashed.generate());
			PGPSignatureSubpacketGenerator unhashed = new PGPSignatureSubpacketGenerator();
			unhashed.setIssuerKeyID(false, this.signingKey.getKeyID());
			generator.setUnhashedSubpackets(unhashed.generate());
			return generator;
		} catch (PGPException e) {
			throw new IllegalStateException("Failed to initialize the " + this.purpose.label() + " signing key", e);
		}
	}
	
	@NonNull
	private String armor(@NonNull PGPSignatureGenerator generator) {
		try {
			ByteArrayOutputStream output = new ByteArrayOutputStream();
			try (ArmoredOutputStream armored = new ArmoredOutputStream(output)) {
				generator.generate().encode(armored);
			}
			return output.toString(StandardCharsets.US_ASCII);
		} catch (IOException | PGPException e) {
			throw new IllegalStateException("Failed to sign with the " + this.purpose.label() + " signing key", e);
		}
	}
	
	/**
	 * What a key of the server signs, each purpose has a key of its own.<br>
	 *
	 * @param label The name in messages and logs
	 * @param fileName The file the generated key is stored in below the storage directory
	 * @param userId The user id of a generated key
	 * @param keyVariable The environment variable of a configured key
	 * @param passphraseVariable The environment variable of the passphrase of a configured key
	 */
	public record Purpose(@NonNull String label, @NonNull String fileName, @NonNull String userId, @NonNull String keyVariable, @NonNull String passphraseVariable) {
		
		public static final Purpose DEBIAN = new Purpose("Debian", "debian-signing-key.asc", "LArtifactory Debian repository signing key", "ARTIFACTORY_DEBIAN_SIGNING_KEY", "ARTIFACTORY_DEBIAN_SIGNING_PASSPHRASE");
		public static final Purpose MAVEN = new Purpose("Maven", "maven-signing-key.asc", "LArtifactory Maven artifact signing key", "ARTIFACTORY_MAVEN_SIGNING_KEY", "ARTIFACTORY_MAVEN_SIGNING_PASSPHRASE");
	}
}
