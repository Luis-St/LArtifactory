package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * A request to move all blobs of one storage location to another one, created with {@link #builder()}.<br>
 * The copies in the source location are always deleted once the blobs moved and the orphan grace period passed,
 * keeping them would make them stray copies the orphan sweep deletes anyway, backups are made with external tools.<br>
 *
 * @param source The id of the location the blobs are moved from
 * @param target The id of the location the blobs are moved to
 * @param verify Whether every copy is read back and compared with its digest before the blob moves
 */
public record MigrationRequest(@NonNull String source, @NonNull String target, boolean verify) {
	
	public MigrationRequest {
		Objects.requireNonNull(source, "Source must not be null");
		Objects.requireNonNull(target, "Target must not be null");
	}
	
	@NonNull
	public static Builder builder() {
		return new Builder();
	}
	
	public static final class Builder {
		
		private @Nullable String source;
		private @Nullable String target;
		private boolean verify = true;
		
		private Builder() {}
		
		@NonNull
		public Builder source(@Nullable String source) {
			this.source = source;
			return this;
		}
		
		@NonNull
		public Builder target(@Nullable String target) {
			this.target = target;
			return this;
		}
		
		/**
		 * Whether every copy is read back and compared, true by default.<br>
		 */
		@NonNull
		public Builder verify(boolean verify) {
			this.verify = verify;
			return this;
		}
		
		/**
		 * @throws IllegalArgumentException If the source or target is missing or both are the same location
		 */
		@NonNull
		public MigrationRequest build() {
			if (this.source == null || this.source.isBlank()) {
				throw new IllegalArgumentException("The source location is required");
			}
			if (this.target == null || this.target.isBlank()) {
				throw new IllegalArgumentException("The target location is required");
			}
			if (this.source.strip().equals(this.target.strip())) {
				throw new IllegalArgumentException("The source and target location must differ");
			}
			return new MigrationRequest(this.source.strip(), this.target.strip(), this.verify);
		}
	}
}
