package net.luis.artifactory.signing;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.Collection;

/**
 * The result of the verification of a signature, or of all signatures of a file.<br>
 * <ul>
 *     <li>{@link #VALID}: made by a trusted key over the content</li>
 *     <li>{@link #INVALID}: made by a trusted key but over other content, or by a revoked or expired key, or not readable</li>
 *     <li>{@link #UNKNOWN_KEY}: made by a key the repository does not trust</li>
 *     <li>{@link #UNSIGNED}: the file has no signature</li>
 *     <li>{@link #UNVERIFIED}: the file has a signature of a format the server detects but does not verify, e.g. a COSE envelope of Notation</li>
 * </ul>
 */
public enum SignatureStatus {
	
	VALID("valid"), INVALID("invalid"), UNKNOWN_KEY("unknown-key"), UNSIGNED("unsigned"), UNVERIFIED("unverified");
	
	private final String id;
	
	SignatureStatus(@NonNull String id) {
		this.id = id;
	}
	
	@Nullable
	public static SignatureStatus byId(@Nullable String id) {
		for (SignatureStatus status : values()) {
			if (status.id.equals(id)) {
				return status;
			}
		}
		return null;
	}
	
	/**
	 * The status of a file with several signatures: valid if one of them is valid, otherwise the most telling of the others,
	 * because one valid signature of a trusted key is enough and a broken signature is more important to report than one of an unknown key.<br>
	 */
	@NonNull
	public static SignatureStatus combine(@NonNull Collection<SignatureStatus> statuses) {
		for (SignatureStatus status : new SignatureStatus[] { VALID, INVALID, UNKNOWN_KEY, UNVERIFIED }) {
			if (statuses.contains(status)) {
				return status;
			}
		}
		return UNSIGNED;
	}
	
	@NonNull
	public String id() {
		return this.id;
	}
}
