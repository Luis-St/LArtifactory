package net.luis.artifactory.retention;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Which manifests of an image of a local OCI repository the job {@code oci-untagged-cleanup} deletes.<br>
 * <p>
 *     A manifest is deleted once no tag points to it and it is older than the minimum age, unless it is still needed by a manifest that is kept:
 * </p>
 * <ul>
 *     <li>a manifest that a tag points to is kept, whether the tag is mutable or not</li>
 *     <li>a manifest pushed more recently than the minimum age is kept, it may belong to a push in progress whose tag or index is pushed last,
 *     a push of a stored manifest counts as well</li>
 *     <li>nothing of an image with a manifest that could not be read is deleted, the unknown references of that manifest could point to any of them</li>
 *     <li>the manifests of a kept index (manifest list) are kept, the index would point to missing manifests otherwise</li>
 *     <li>a referrer (signature, sbom, attestation) whose {@code subject} is a kept manifest is kept</li>
 *     <li>the subject of a kept referrer is kept, a kept signature should not point to a missing image</li>
 * </ul>
 * The rules are applied until nothing changes, so a referrer of a manifest of a tagged index is kept as well.<br>
 *
 * @param minAge The age a manifest must have before it is deleted, at least one day
 * @param dryRun Whether the job only reports what it would delete
 */
public record OciCleanupPolicy(@NonNull Duration minAge, boolean dryRun) {

	public static final long DEFAULT_MIN_AGE_DAYS = 7;
	public static final long MAX_MIN_AGE_DAYS = 3650;

	public OciCleanupPolicy {
		Objects.requireNonNull(minAge, "Minimum age must not be null");
		if (minAge.toDays() < 1 || minAge.toDays() > MAX_MIN_AGE_DAYS) {
			throw new IllegalArgumentException("The minimum age of an untagged manifest must be between 1 and " + MAX_MIN_AGE_DAYS + " days");
		}
	}

	@NonNull
	public static Builder builder() {
		return new Builder();
	}

	/**
	 * Selects the manifests of one image that are deleted.<br>
	 *
	 * @param manifests The manifests of the image
	 * @param tags The tags of the image, the digest each points to by tag
	 * @param now The time the age is measured against
	 * @return The manifests to delete, oldest first
	 */
	@NonNull
	public List<Manifest> select(@NonNull Collection<Manifest> manifests, @NonNull Map<String, String> tags, @NonNull Instant now) {
		Objects.requireNonNull(manifests, "Manifests must not be null");
		Objects.requireNonNull(tags, "Tags must not be null");
		Objects.requireNonNull(now, "Now must not be null");
		Map<String, Manifest> byDigest = new LinkedHashMap<>();
		manifests.forEach(manifest -> byDigest.put(manifest.digest(), manifest));
		// The references of an unreadable manifest are unknown, it may be an index of any other manifest of the image or refer to one
		if (byDigest.values().stream().anyMatch(manifest -> !manifest.readable())) {
			return List.of();
		}
		Set<String> tagged = new HashSet<>(tags.values());
		Instant threshold = now.minus(this.minAge);

		Set<String> kept = new HashSet<>();
		for (Manifest manifest : byDigest.values()) {
			if (tagged.contains(manifest.digest()) || !manifest.pushedAt().isBefore(threshold) || !manifest.readable()) {
				kept.add(manifest.digest());
			}
		}
		boolean changed = true;
		while (changed) {
			changed = false;
			for (Manifest manifest : byDigest.values()) {
				if (kept.contains(manifest.digest())) {
					for (String child : manifest.children()) {
						changed |= byDigest.containsKey(child) && kept.add(child);
					}
					if (manifest.subject() != null) {
						changed |= byDigest.containsKey(manifest.subject()) && kept.add(manifest.subject());
					}
				} else if (manifest.subject() != null && kept.contains(manifest.subject())) {
					changed |= kept.add(manifest.digest());
				}
			}
		}
		return byDigest.values().stream()
			.filter(manifest -> !kept.contains(manifest.digest()))
			.sorted(Comparator.comparing(Manifest::pushedAt).thenComparing(Manifest::digest))
			.toList();
	}

	/**
	 * A stored manifest of an image.<br>
	 *
	 * @param digest The digest of the manifest
	 * @param pushedAt When the manifest was pushed last, a push of a stored manifest restarts its minimum age
	 * @param size The size of the manifest itself in bytes, its layers are freed by the blob garbage collection
	 * @param children The digests of the manifests an index lists, empty for an image manifest
	 * @param subject The digest of the manifest a referrer refers to, null if the manifest is no referrer
	 * @param readable Whether the manifest could be read, an unreadable manifest is always kept because its references are unknown
	 */
	public record Manifest(@NonNull String digest, @NonNull Instant pushedAt, long size, @NonNull List<String> children, @Nullable String subject, boolean readable) {

		public Manifest {
			Objects.requireNonNull(digest, "Digest must not be null");
			Objects.requireNonNull(pushedAt, "Push time must not be null");
			children = List.copyOf(children);
		}
	}

	public static final class Builder {

		private Duration minAge = Duration.ofDays(DEFAULT_MIN_AGE_DAYS);
		private boolean dryRun = true;

		private Builder() {}

		/**
		 * The age in days a manifest must have before it is deleted, {@value #DEFAULT_MIN_AGE_DAYS} by default.<br>
		 */
		@NonNull
		public Builder minAgeDays(long days) {
			if (days < 1 || days > MAX_MIN_AGE_DAYS) {
				throw new IllegalArgumentException("The minimum age of an untagged manifest must be between 1 and " + MAX_MIN_AGE_DAYS + " days");
			}
			this.minAge = Duration.ofDays(days);
			return this;
		}

		/**
		 * Whether the job only reports what it would delete, true by default because deleting is destructive.<br>
		 */
		@NonNull
		public Builder dryRun(boolean dryRun) {
			this.dryRun = dryRun;
			return this;
		}

		@NonNull
		public OciCleanupPolicy build() {
			return new OciCleanupPolicy(this.minAge, this.dryRun);
		}
	}
}
