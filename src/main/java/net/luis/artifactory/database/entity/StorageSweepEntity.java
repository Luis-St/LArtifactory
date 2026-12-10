package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * The progress of the full sweep of a storage location, which lists the location one prefix directory {@code blobs/ab} at a time.<br>
 * The progress is stored after every prefix, so a pass that did not finish in one run of the job continues in the next one.<br>
 *
 * @param location The id of the storage location
 * @param nextPrefix The prefix the pass in progress continues with, null if no pass is in progress
 * @param requested Whether an administrator started a pass by hand that has not started yet
 * @param startedAt When the pass in progress or the last pass started, null if the location was never swept
 * @param finishedAt When the last pass that went through all prefixes finished, null if none did
 * @param deletedBlobs The orphans and stray copies the pass in progress or the last pass deleted
 * @param missingBlobs The blobs recorded in the location the pass in progress or the last pass did not find there
 * @param deletedParts The leftover temporary files of uploads the pass in progress or the last pass deleted
 */
public record StorageSweepEntity(
	@NonNull String location,
	@Nullable String nextPrefix,
	boolean requested,
	@Nullable Instant startedAt,
	@Nullable Instant finishedAt,
	long deletedBlobs,
	long missingBlobs,
	long deletedParts
) {}
