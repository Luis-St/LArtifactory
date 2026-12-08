package net.luis.artifactory.signing;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * The verification result of the signatures of a file or an OCI manifest.<br>
 *
 * @param status The overall status, see {@link SignatureStatus#combine}
 * @param signatures The signatures that were found, empty if the file is unsigned
 * @param checkedAt When the signatures were verified
 */
public record SignatureCheck(@NonNull String status, @NonNull List<Signature> signatures, @NonNull Instant checkedAt) {
	
	public SignatureCheck {
		Objects.requireNonNull(status, "Status must not be null");
		signatures = List.copyOf(signatures);
		Objects.requireNonNull(checkedAt, "Checked at must not be null");
	}
	
	/**
	 * The check of a file with the given signatures, the overall status is combined from theirs.<br>
	 */
	@NonNull
	public static SignatureCheck of(@NonNull List<Signature> signatures) {
		return new SignatureCheck(SignatureStatus.combine(signatures.stream().map(Signature::statusValue).toList()).id(), signatures, Instant.now());
	}
	
	@NonNull
	public SignatureStatus statusValue() {
		return Objects.requireNonNullElse(SignatureStatus.byId(this.status), SignatureStatus.UNSIGNED);
	}
	
	public boolean valid() {
		return this.statusValue() == SignatureStatus.VALID;
	}
	
	/**
	 * The first signature with the overall status, whose key and detail describe the file best.<br>
	 */
	@Nullable
	public Signature primary() {
		return this.signatures.stream().filter(signature -> signature.status().equals(this.status)).findFirst().orElse(null);
	}
	
	/**
	 * One signature of a file.<br>
	 *
	 * @param format {@code openpgp}, {@code cosign} or {@code notation}
	 * @param status The status of this signature, a {@link SignatureStatus} id
	 * @param keyFingerprint The fingerprint of the key that made the signature (or of the trusted key that verified it), null if it is unknown
	 * @param signer The user id of the key or the subject of the certificate, null if unknown
	 * @param detail Why a signature is not valid, or a remark about a valid one
	 * @param reference Where the signature is, the path of an {@code .asc} file or the digest of an OCI signature manifest, null if it is stored with the file
	 */
	public record Signature(@NonNull String format, @NonNull String status, @Nullable String keyFingerprint, @Nullable String signer, @Nullable String detail, @Nullable String reference) {
		
		@NonNull
		public static Signature of(@NonNull String format, @NonNull SignatureStatus status, @Nullable String keyFingerprint, @Nullable String signer, @Nullable String detail) {
			return new Signature(format, status.id(), keyFingerprint, signer, detail, null);
		}
		
		@NonNull
		public SignatureStatus statusValue() {
			return Objects.requireNonNullElse(SignatureStatus.byId(this.status), SignatureStatus.INVALID);
		}
		
		@NonNull
		public Signature withReference(@Nullable String reference) {
			return new Signature(this.format, this.status, this.keyFingerprint, this.signer, this.detail, reference);
		}
	}
}
