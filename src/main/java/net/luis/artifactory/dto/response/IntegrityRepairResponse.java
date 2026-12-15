package net.luis.artifactory.dto.response;

import org.jspecify.annotations.Nullable;

/**
 * The state of a file after a repair.<br>
 *
 * @param problem The problem the file still has, null if it is fine or was deleted
 */
public record IntegrityRepairResponse(@Nullable IntegrityProblemResponse problem) {}
