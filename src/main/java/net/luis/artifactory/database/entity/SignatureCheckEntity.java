package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;

import java.time.Instant;

/**
 * The stored result of the verification of the signatures of a file or an OCI manifest.<br>
 *
 * @param repository The name of the repository
 * @param path The path of the verified file, the manifest path of an OCI manifest
 * @param state The hash of everything the result depends on, the content, the signatures and the trusted keys, the file is verified again once it changed
 * @param status The overall status, {@code valid}, {@code invalid}, {@code unknown-key}, {@code unsigned} or {@code unverified}
 * @param result The result as json, the status with the details of every signature
 * @param checkedAt When the file was verified
 */
public record SignatureCheckEntity(
	@NonNull String repository,
	@NonNull String path,
	@NonNull String state,
	@NonNull String status,
	@NonNull String result,
	@NonNull Instant checkedAt
) {}
