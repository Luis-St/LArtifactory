package net.luis.artifactory.storage;

import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;

/**
 * A storage location in a directory of the host or container, which may be a network share mounted by the operator.<br>
 *
 * @param path The absolute directory, the blobs are stored in its subdirectory {@code blobs}, null to follow {@code ARTIFACTORY_STORAGE_PATH}
 */
public record LocalLocationConfig(@Nullable Path path) implements LocationConfig {
	
	private static final int MAX_PATH_LENGTH = 1024;
	
	public LocalLocationConfig {
		if (path != null && !path.isAbsolute()) {
			throw new IllegalArgumentException("The path of a local storage location must be absolute");
		}
	}
	
	@NonNull
	public static Builder builder() {
		return new Builder();
	}
	
	@NonNull
	static LocalLocationConfig fromJson(@NonNull ObjectNode node) {
		return builder().path(Json.text(node, "path")).build();
	}
	
	/**
	 * The directory the blobs are stored in, the storage path of the server if no path is configured.<br>
	 */
	@NonNull
	public Path effectivePath(@NonNull Path storagePath) {
		return this.path == null ? Objects.requireNonNull(storagePath, "Storage path must not be null") : this.path;
	}
	
	@Override
	public @NonNull String type() {
		return LOCAL;
	}
	
	@Override
	public @NonNull ObjectNode toJson() {
		ObjectNode node = Json.object();
		if (this.path != null) {
			node.put("path", this.path.toString());
		}
		return node;
	}
	
	public static final class Builder {
		
		private @Nullable String path;
		
		private Builder() {}
		
		/**
		 * @param path The absolute directory, null or blank to follow {@code ARTIFACTORY_STORAGE_PATH}
		 */
		@NonNull
		public Builder path(@Nullable String path) {
			this.path = path;
			return this;
		}
		
		/**
		 * @throws IllegalArgumentException If the path is not absolute, too long or contains {@code ..}
		 */
		@NonNull
		public LocalLocationConfig build() {
			if (this.path == null || this.path.isBlank()) {
				return new LocalLocationConfig(null);
			}
			String value = this.path.strip();
			if (value.length() > MAX_PATH_LENGTH) {
				throw new IllegalArgumentException("The path must have at most " + MAX_PATH_LENGTH + " characters");
			}
			Path parsed;
			try {
				parsed = Path.of(value);
			} catch (InvalidPathException e) {
				throw new IllegalArgumentException("Invalid path: " + e.getMessage());
			}
			if (!parsed.isAbsolute()) {
				throw new IllegalArgumentException("The path of a local storage location must be absolute");
			}
			for (Path part : parsed) {
				if ("..".equals(part.toString())) {
					throw new IllegalArgumentException("The path must not contain '..'");
				}
			}
			return new LocalLocationConfig(parsed.normalize());
		}
	}
}
