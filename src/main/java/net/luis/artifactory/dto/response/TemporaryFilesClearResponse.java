package net.luis.artifactory.dto.response;

/**
 * The result of clearing the temporary directory.<br>
 *
 * @param deletedFiles The number of deleted files
 * @param deletedBytes The size of the deleted files
 * @param skippedFiles The files kept because they were modified within the minimum age or belong to an open upload
 * @param minAgeMinutes The minimum age the files were cleared with
 */
public record TemporaryFilesClearResponse(int deletedFiles, long deletedBytes, int skippedFiles, long minAgeMinutes) {}
