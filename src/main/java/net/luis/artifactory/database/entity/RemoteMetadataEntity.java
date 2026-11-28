package net.luis.artifactory.database.entity;

import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.time.Instant;

/**
 * A metadata document a remote repository fetched from its upstream, e.g. an npm packument, a PyPI project page or a Cargo index file.<br>
 * The documents are kept in a table instead of as files of the repository, because they are not artifacts: they are rewritten for every request,
 * they would show up in the file lists and they would count towards the storage quota, which limits the cached artifacts.<br>
 *
 * @param repository The remote repository
 * @param key The key of the document within the repository, e.g. {@code packument/left-pad}
 * @param content The document as fetched from the upstream, decoded as UTF-8
 * @param contentType The content type of the upstream response
 * @param url The url that answered, relative links of the document resolve against it
 * @param etag The entity tag of the upstream response, used to revalidate the document
 * @param lastModified The {@code Last-Modified} header of the upstream response, used to revalidate the document
 * @param fetchedAt When the document was fetched or last revalidated
 */
public record RemoteMetadataEntity(
	@NonNull String repository,
	@NonNull String key,
	@NonNull String content,
	@Nullable String contentType,
	@NonNull String url,
	@Nullable String etag,
	@Nullable String lastModified,
	@NonNull Instant fetchedAt
) {}
