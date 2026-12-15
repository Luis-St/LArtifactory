package net.luis.artifactory.handler.format;

import net.luis.artifactory.Services;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.PackageVersionEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.signing.*;
import net.luis.artifactory.storage.BlobStore;
import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.regex.Pattern;

/**
 * Finds and verifies the signatures of OCI manifests and refuses the pull of a manifest without a valid signature if the repository requires signatures.<br>
 * <p>
 *     The signatures of a manifest are the manifest of the cosign tag {@code sha256-<hex>.sig} and the referrers of the manifest with the artifact type of
 *     a cosign signature, a Sigstore bundle or a Notation signature. They are found with the same resolution as a pull, so a remote repository finds
 *     the signatures of its upstream and a virtual repository those of all members, also when the signature is stored in another member than the image.
 *     A result is stored with the digests of the signatures it was computed from and the trusted keys of the repository, so only a new signature or a changed key
 *     verifies a manifest again.
 * </p>
 */
final class OciSignatures {

	private static final int MAX_SIGNATURE_SIZE = 1024 * 1024;
	private static final int MAX_APPROVED = 10_000;
	private static final Pattern SIGNATURE_TAG = Pattern.compile("sha256-[a-f0-9]{64}\\.(sig|att|sbom)");
	private static final Set<String> SIGNATURE_LAYERS = Set.of(CosignVerifier.SIMPLE_SIGNING, "application/vnd.dsse.envelope.v1+json", NotationVerifier.JWS, NotationVerifier.COSE);
	private static final Set<String> SIGNATURE_TYPES = Set.of(CosignVerifier.ARTIFACT_TYPE, NotationVerifier.ARTIFACT_TYPE);
	/**
	 * The artifact, config and layer types of attestations and SBOMs, which cosign and other tools attach to an image.<br>
	 */
	private static final Set<String> REFERRER_TYPES = Set.of("application/vnd.in-toto+json", "application/vnd.dev.cosign.attestation.v1+json", "application/spdx+json", "text/spdx",
		"text/spdx+json", "application/vnd.cyclonedx+json", "application/vnd.cyclonedx+xml", "application/vnd.cyclonedx", "application/vnd.syft+json");
	private final Services services;
	private final OciHandler handler;
	/**
	 * The platform manifests of indexes that were verified as valid, by repository, image and digest of the platform manifest, to the digest of the index.<br>
	 * A client pulls the index before its platform manifest, a remote repository without cache could not find the index of a platform manifest otherwise.<br>
	 */
	private final Map<String, String> approved = Collections.synchronizedMap(new LinkedHashMap<>(256, 0.75f, true) {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
			return this.size() > MAX_APPROVED;
		}
	});

	OciSignatures(@NonNull Services services, @NonNull OciHandler handler) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
		this.handler = Objects.requireNonNull(handler, "Handler must not be null");
	}

	/**
	 * Whether a tag is one of the tags cosign stores the signatures, attestations or SBOMs of a manifest at, {@code sha256-<hex>.sig}.<br>
	 */
	static boolean isSignatureTag(@NonNull String tag) {
		return SIGNATURE_TAG.matcher(tag).matches();
	}
	
	/**
	 * Whether a manifest is itself a signature, an attestation or an SBOM of another manifest, such artifacts are not signed themselves
	 * and stay pullable if the repository requires signatures, the clients that verify signatures pull them.<br>
	 * Only the content of the manifest decides, never the tag it is pulled by or a {@code subject}, both of which an ordinary image can carry:
	 * its artifact type or config media type is a known signature, attestation or SBOM type, or every layer is a signature, attestation or SBOM layer
	 * (the manifests cosign stores at {@code sha256-<hex>.sig}). A manifest with a filesystem layer is never exempt, a runtime could run it.<br>
	 */
	static boolean isReferrer(@NonNull JsonNode manifest) {
		JsonNode layers = manifest.path("layers");
		for (JsonNode layer : layers) {
			if (isFilesystemLayer(Json.text(layer, "mediaType", ""))) {
				return false;
			}
		}
		if (isReferrerType(Json.text(manifest, "artifactType", "")) || isReferrerType(Json.text(manifest.path("config"), "mediaType", ""))) {
			return true;
		}
		if (!layers.isArray() || layers.isEmpty()) {
			return false;
		}
		for (JsonNode layer : layers) {
			if (!isReferrerType(Json.text(layer, "mediaType", ""))) {
				return false;
			}
		}
		return true;
	}
	
	/**
	 * Whether a media type is the type of a signature, an attestation or an SBOM.<br>
	 */
	private static boolean isReferrerType(@NonNull String mediaType) {
		return SIGNATURE_TYPES.contains(mediaType) || SIGNATURE_LAYERS.contains(mediaType) || REFERRER_TYPES.contains(mediaType) || mediaType.startsWith(CosignVerifier.BUNDLE_PREFIX);
	}
	
	/**
	 * Whether a layer media type is a filesystem layer a container runtime unpacks, a tar archive in any compression.<br>
	 */
	private static boolean isFilesystemLayer(@NonNull String mediaType) {
		return mediaType.startsWith("application/vnd.oci.image.layer.") || mediaType.startsWith("application/vnd.docker.image.rootfs.");
	}

	@Nullable
	private static JsonNode parse(byte @NonNull [] content) {
		try {
			JsonNode node = Json.parse(content);
			return node.isObject() ? node : null;
		} catch (JacksonException e) {
			return null;
		}
	}

	/**
	 * The content of a resolved manifest, read from the storage if it is stored.<br>
	 */
	byte @NonNull [] content(OciHandler.@NonNull ResolvedManifest manifest) throws Exception {
		return manifest.content() != null ? manifest.content() : this.services.artifacts().blobStore().read(Objects.requireNonNull(manifest.file()).file().sha256());
	}

	/**
	 * Verifies the signatures of a manifest with the trusted keys of the repository, the stored result if neither the signatures nor the keys changed.<br>
	 */
	@NonNull
	SignatureCheck verify(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image, @NonNull String digest) throws Exception {
		List<Reference> references = this.references(repository, kind, principal, image, digest);
		StringBuilder state = new StringBuilder(digest);
		references.stream().map(Reference::digest).sorted().forEach(reference -> state.append('\n').append(reference));
		return this.services.signatures().check(repository.name(), OciHandler.manifestPath(image, digest), BlobStore.sha256Hex(state.toString()), keys -> {
			List<SignatureCheck.Signature> signatures = new ArrayList<>();
			for (Reference reference : references) {
				signatures.addAll(this.verifyReference(repository, kind, principal, image, digest, reference, keys));
			}
			return SignatureCheck.of(signatures);
		});
	}

	/**
	 * Finds the signature manifests of a manifest: the manifest of the cosign tag and the referrers with the artifact type of a signature.<br>
	 */
	@NonNull
	private List<Reference> references(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image, @NonNull String digest) throws Exception {
		Map<String, Reference> references = new LinkedHashMap<>();
		OciHandler.ResolvedManifest tagged = this.handler.resolveManifest(repository, kind, principal, image, CosignVerifier.signatureTag(digest), OciHandler.OCI_MANIFEST + ", " + OciHandler.DOCKER_MANIFEST);
		if (tagged != null) {
			references.put(tagged.digest(), new Reference(tagged.digest(), CosignVerifier.ARTIFACT_TYPE));
		}
		Map<String, JsonNode> referrers = this.handler.referrerDescriptors(repository, kind, principal, image, digest, null);
		if (referrers != null) {
			for (Map.Entry<String, JsonNode> referrer : referrers.entrySet()) {
				String artifactType = Json.text(referrer.getValue(), "artifactType", "");
				if (SIGNATURE_TYPES.contains(artifactType) || artifactType.startsWith(CosignVerifier.BUNDLE_PREFIX)) {
					references.putIfAbsent(referrer.getKey(), new Reference(referrer.getKey(), artifactType));
				}
			}
		}
		return List.copyOf(references.values());
	}

	/**
	 * Verifies the signatures in one signature manifest, a manifest of cosign 2 has one signature per layer.<br>
	 */
	@NonNull
	private List<SignatureCheck.Signature> verifyReference(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image, @NonNull String digest,
														   @NonNull Reference reference, TrustedKeyService.@NonNull KeySet keys) throws Exception {
		String format = NotationVerifier.ARTIFACT_TYPE.equals(reference.artifactType()) ? NotationVerifier.FORMAT : CosignVerifier.FORMAT;
		OciHandler.ResolvedManifest resolved = this.handler.resolveManifest(repository, kind, principal, image, reference.digest(), OciHandler.OCI_MANIFEST + ", " + OciHandler.DOCKER_MANIFEST);
		JsonNode manifest = resolved == null ? null : parse(this.content(resolved));
		if (manifest == null) {
			return List.of(SignatureCheck.Signature.of(format, SignatureStatus.INVALID, null, null, "The signature manifest can not be read").withReference(reference.digest()));
		}
		List<SignatureCheck.Signature> signatures = new ArrayList<>();
		for (JsonNode layer : manifest.path("layers")) {
			String mediaType = Json.text(layer, "mediaType", "");
			String layerDigest = Json.text(layer, "digest", "");
			SignatureCheck.Signature signature;
			if (CosignVerifier.SIMPLE_SIGNING.equals(mediaType)) {
				String value = Json.text(layer.path("annotations"), CosignVerifier.SIGNATURE_ANNOTATION);
				byte[] payload = value == null ? null : this.handler.readBlob(repository, kind, principal, image, layerDigest, MAX_SIGNATURE_SIZE);
				signature = value == null ? SignatureCheck.Signature.of(format, SignatureStatus.INVALID, null, null, "The layer has no signature annotation")
					: payload == null ? SignatureCheck.Signature.of(format, SignatureStatus.INVALID, null, null, "The signature payload " + layerDigest + " can not be read")
					: CosignVerifier.simpleSigning(payload, value, digest, keys.publicKeys());
			} else if (mediaType.startsWith(CosignVerifier.BUNDLE_PREFIX)) {
				byte[] bundle = this.handler.readBlob(repository, kind, principal, image, layerDigest, MAX_SIGNATURE_SIZE);
				signature = bundle == null ? SignatureCheck.Signature.of(format, SignatureStatus.INVALID, null, null, "The Sigstore bundle " + layerDigest + " can not be read")
					: CosignVerifier.bundle(bundle, digest, keys.publicKeys());
			} else if (NotationVerifier.JWS.equals(mediaType)) {
				byte[] envelope = this.handler.readBlob(repository, kind, principal, image, layerDigest, MAX_SIGNATURE_SIZE);
				signature = envelope == null ? SignatureCheck.Signature.of(format, SignatureStatus.INVALID, null, null, "The signature envelope " + layerDigest + " can not be read")
					: NotationVerifier.jws(envelope, digest, keys.certificates());
			} else if (NotationVerifier.COSE.equals(mediaType)) {
				signature = NotationVerifier.unverified(mediaType);
			} else {
				continue;
			}
			if (signature != null) {
				signatures.add(signature.withReference(reference.digest()));
			}
		}
		return signatures;
	}

	/**
	 * Refuses a manifest without a valid signature of a trusted key, the caller checked that the repository requires signatures.<br>
	 * A platform manifest is also accepted if a valid signed index of the image lists it, because cosign signs the index a tag points to,
	 * and a client resolves the platform manifest by digest after it pulled the index.<br>
	 *
	 * @param reference The tag or digest the manifest was requested with
	 * @throws HttpError 403 {@code DENIED} if the manifest has no valid signature
	 */
	void require(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image, @NonNull String reference,
				 OciHandler.@NonNull ResolvedManifest resolved) throws Exception {
		byte[] content = this.content(resolved);
		JsonNode manifest = parse(content);
		if (manifest == null || isReferrer(manifest)) {
			return;
		}
		String digest = resolved.digest();
		SignatureCheck check = this.verify(repository, kind, principal, image, digest);
		if (check.valid()) {
			if (manifest.has("manifests")) {
				for (JsonNode child : manifest.path("manifests")) {
					String childDigest = Json.text(child, "digest");
					if (childDigest != null) {
						this.approved.put(repository.name() + "\n" + image + "\n" + childDigest, digest);
					}
				}
			}
			return;
		}
		if (!manifest.has("manifests") && this.signedIndex(repository, kind, principal, image, digest)) {
			return;
		}
		SignatureCheck.Signature primary = check.primary();
		String reason = switch (check.statusValue()) {
			case UNSIGNED -> "has no signature";
			case UNKNOWN_KEY -> "is signed by a key the repository does not trust" + (primary != null && primary.keyFingerprint() != null ? " (" + primary.keyFingerprint() + ")" : "");
			case UNVERIFIED -> "has a signature the server can not verify" + (primary != null && primary.detail() != null ? " (" + primary.detail() + ")" : "");
			default -> "has an invalid signature" + (primary != null && primary.detail() != null ? " (" + primary.detail() + ")" : "");
		};
		throw OciHandler.error(403, "DENIED", "The manifest " + digest + " of " + image + " " + reason + ", the repository " + repository.name() + " requires a valid signature of a trusted key");
	}

	/**
	 * Whether a valid signed index of the image lists the platform manifest: an index that was verified before, or a stored index of the repository or its members.<br>
	 */
	private boolean signedIndex(@NonNull RepositoryEntity repository, @NonNull RepositoryClass kind, @Nullable Principal principal, @NonNull String image, @NonNull String digest) throws Exception {
		String index = this.approved.get(repository.name() + "\n" + image + "\n" + digest);
		if (index != null && this.verify(repository, kind, principal, image, index).valid()) {
			return true;
		}
		List<RepositoryEntity> stores = new ArrayList<>();
		if (kind == RepositoryClass.VIRTUAL) {
			for (RepositoryAccess member : this.handler.members(repository, principal, image)) {
				stores.add(member.repository());
			}
		} else {
			stores.add(repository);
		}
		for (RepositoryEntity store : stores) {
			for (PackageVersionEntity version : this.services.packages().versions(store.name(), image)) {
				String mediaType = Json.text(Json.parseObject(version.metadata()), "mediaType", "");
				if (!OciHandler.INDEX_TYPES.contains(mediaType) || version.version().equals(index)) {
					continue;
				}
				FileEntity file = this.services.artifacts().get(store.name(), OciHandler.manifestPath(image, version.version()));
				JsonNode candidate = file == null ? null : parse(this.services.artifacts().blobStore().read(file.sha256()));
				if (candidate == null) {
					continue;
				}
				boolean lists = false;
				for (JsonNode child : candidate.path("manifests")) {
					lists |= digest.equals(Json.text(child, "digest"));
				}
				if (lists && this.verify(repository, kind, principal, image, version.version()).valid()) {
					return true;
				}
			}
		}
		return false;
	}

	/**
	 * The signature status of a manifest for the version page, nothing for a manifest that is itself a signature or another referrer.<br>
	 */
	@NonNull
	List<FileSignature> signatures(@NonNull RepositoryAccess access, @NonNull String image, @NonNull String digest) throws Exception {
		RepositoryEntity repository = access.repository();
		RepositoryClass kind = this.handler.classOf(repository);
		OciHandler.ResolvedManifest resolved = this.handler.resolveManifest(repository, kind, access.principal(), image, digest, null);
		JsonNode manifest = resolved == null ? null : parse(this.content(resolved));
		if (manifest == null || isReferrer(manifest)) {
			return List.of();
		}
		return List.of(new FileSignature(digest, this.verify(repository, kind, access.principal(), image, digest), false));
	}

	/**
	 * Verifies every manifest of a local repository that is not itself a referrer, only the manifests whose signatures or keys changed are verified again.<br>
	 */
	FormatHandler.@NonNull SignatureSummary verifyAll(@NonNull RepositoryEntity repository) throws Exception {
		int files = 0;
		int valid = 0;
		for (String image : this.services.packages().packageNames(repository.name())) {
			for (PackageVersionEntity version : this.services.packages().versions(repository.name(), image)) {
				FileEntity file = this.services.artifacts().get(repository.name(), OciHandler.manifestPath(image, version.version()));
				JsonNode manifest = file == null ? null : parse(this.services.artifacts().blobStore().read(file.sha256()));
				if (manifest == null || isReferrer(manifest)) {
					continue;
				}
				files++;
				if (this.verify(repository, RepositoryClass.LOCAL, null, image, version.version()).valid()) {
					valid++;
				}
			}
		}
		return new FormatHandler.SignatureSummary(files, valid);
	}

	/**
	 * A signature manifest of a manifest.<br>
	 *
	 * @param digest The digest of the signature manifest
	 * @param artifactType The artifact type of the signature, the cosign type for the manifest of the cosign tag
	 */
	private record Reference(@NonNull String digest, @NonNull String artifactType) {}
}
