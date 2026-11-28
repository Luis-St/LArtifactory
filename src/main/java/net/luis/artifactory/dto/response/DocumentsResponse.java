package net.luis.artifactory.dto.response;

import net.luis.artifactory.repository.DocumentService;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

/**
 * The README and the LICENSE of a package version or of a folder of a generic repository.<br>
 *
 * @param readme The README, null if there is none
 * @param license The LICENSE (the copyright file of a Debian package), null if there is none
 */
public record DocumentsResponse(
	@Nullable DocumentResponse readme,
	@Nullable DocumentResponse license
) {
	
	@NonNull
	public static DocumentsResponse of(DocumentService.@NonNull Documents documents) {
		return new DocumentsResponse(DocumentResponse.of(documents.readme()), DocumentResponse.of(documents.license()));
	}
	
	/**
	 * One document.<br>
	 *
	 * @param name The file name it was read from, e.g. {@code README.md}
	 * @param format {@code markdown} or {@code text}, the web ui renders markdown and shows everything else as it is
	 * @param content The text, at most 256 KiB
	 * @param truncated Whether the file was longer and was cut off
	 */
	public record DocumentResponse(@NonNull String name, @NonNull String format, @NonNull String content, boolean truncated) {
		
		@Nullable
		public static DocumentResponse of(DocumentService.@Nullable Document document) {
			return document == null ? null : new DocumentResponse(document.name(), document.format(), document.content(), document.truncated());
		}
	}
}
