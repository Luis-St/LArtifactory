package net.luis.artifactory.storage;

import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import tools.jackson.databind.node.ObjectNode;

/**
 * The configuration of a storage location, an immutable record created with the validating builder of its type.<br>
 * It is stored as json in the database, including its secrets, the api never returns the secrets.<br>
 */
public sealed interface LocationConfig permits LocalLocationConfig, SftpLocationConfig {
	
	String LOCAL = "local";
	String SFTP = "sftp";
	
	/**
	 * Reads a stored configuration.<br>
	 *
	 * @throws IllegalArgumentException If the type is unknown or the configuration is not valid (any more)
	 */
	@NonNull
	static LocationConfig parse(@NonNull String type, @NonNull String json) {
		ObjectNode node = Json.parseObject(json);
		return switch (type) {
			case LOCAL -> LocalLocationConfig.fromJson(node);
			case SFTP -> SftpLocationConfig.fromJson(node);
			default -> throw new IllegalArgumentException("Unknown storage location type: " + type);
		};
	}
	
	/**
	 * The type of the location, {@value #LOCAL} or {@value #SFTP}.<br>
	 */
	@NonNull
	String type();
	
	/**
	 * The stored form of the configuration, including its secrets.<br>
	 */
	@NonNull
	ObjectNode toJson();
}
