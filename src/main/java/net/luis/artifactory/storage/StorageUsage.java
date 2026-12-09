package net.luis.artifactory.storage;

/**
 * The space of the file system behind a storage backend.<br>
 *
 * @param freeBytes The bytes that can still be written
 * @param totalBytes The size of the file system
 */
public record StorageUsage(long freeBytes, long totalBytes) {}
