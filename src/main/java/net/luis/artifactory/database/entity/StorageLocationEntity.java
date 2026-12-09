package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A storage location the content of the blobs is stored in.<br>
 *
 * @param id The unique id, {@code default} for the location the schema migration created
 * @param name The unique name shown to administrators
 * @param type The type of the location, {@code local} or {@code sftp}
 * @param config The configuration of the location as json, including its secrets
 * @param state The state of the location, {@code active}, {@code read_only} or {@code draining}
 * @param writeTarget Whether new blobs are written to this location, exactly one location is the write target
 * @param createdAt When the location was created
 * @param createdBy The administrator that created the location, null for the default location
 * @param marker The random id written to the marker file in the root of the location, deletions only happen while the root holds it
 */
public record StorageLocationEntity(
	@NonNull String id,
	@NonNull String name,
	@NonNull String type,
	@NonNull String config,
	@NonNull String state,
	boolean writeTarget,
	@NonNull Instant createdAt,
	@Nullable String createdBy,
	@NonNull String marker
) {
	
	/**
	 * A copy of this location with another state.<br>
	 */
	@NonNull
	public StorageLocationEntity withState(@NonNull String state) {
		return new StorageLocationEntity(this.id, this.name, this.type, this.config, state, this.writeTarget, this.createdAt, this.createdBy, this.marker);
	}
	
	/**
	 * A copy of this location that is or is not the write target.<br>
	 */
	@NonNull
	public StorageLocationEntity withWriteTarget(boolean writeTarget) {
		return new StorageLocationEntity(this.id, this.name, this.type, this.config, this.state, writeTarget, this.createdAt, this.createdBy, this.marker);
	}
}
