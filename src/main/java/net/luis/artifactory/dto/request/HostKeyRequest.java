package net.luis.artifactory.dto.request;

import org.jspecify.annotations.Nullable;

/**
 * A server whose ssh host key is looked up.<br>
 *
 * @param port The ssh port, 22 if omitted
 */
public record HostKeyRequest(@Nullable String host, @Nullable Integer port) {}
