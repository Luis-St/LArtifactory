package net.luis.artifactory.storage;

import org.jspecify.annotations.NonNull;

import java.nio.file.Path;

/**
 * Reads the content of a blob from a local file, see {@link LocalBlobs#withLocalFile(String, PathFunction)}.<br>
 * The file must not be kept or changed, it may be a temporary download that is deleted once the function returned.<br>
 *
 * @param <T> The type of the result
 * @param <X> The type of the exception the function throws
 */
@FunctionalInterface
public interface PathFunction<T, X extends Exception> {
	
	T apply(@NonNull Path path) throws X;
}
