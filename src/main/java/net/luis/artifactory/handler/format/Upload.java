package net.luis.artifactory.handler.format;

import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.storage.StoredBlob;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * An upload of the web ui ({@code POST /api/repositories/{type}/{name}/upload}), the form fields and the stored files of one {@code multipart/form-data} request.<br>
 * The format handler of the repository publishes it with the validation and the storage of its own protocol.<br>
 *
 * @param access The access of the caller to the repository, it has the {@code WRITE} level on at least a part of it
 * @param fields The form fields by name
 * @param files The uploaded files in the order of the request
 */
public record Upload(@NonNull RepositoryAccess access, @NonNull Map<String, String> fields, @NonNull List<Part> files) {

	public Upload {
		Objects.requireNonNull(access, "Access must not be null");
		fields = Map.copyOf(fields);
		files = List.copyOf(files);
	}

	@NonNull
	public RepositoryEntity repository() {
		return this.access.repository();
	}

	@Nullable
	public String username() {
		return this.access.principal() == null ? null : this.access.principal().username();
	}

	/**
	 * The value of a form field, null if it is missing or blank.<br>
	 */
	@Nullable
	public String field(@NonNull String name) {
		String value = this.fields.get(name);
		return value == null || value.isBlank() ? null : value.strip();
	}

	/**
	 * The value of a form field.<br>
	 *
	 * @throws HttpError 400 if the field is missing or blank
	 */
	@NonNull
	public String requireField(@NonNull String name) {
		String value = this.field(name);
		if (value == null) {
			throw HttpError.badRequest("Missing field: " + name);
		}
		return value;
	}

	/**
	 * The first file of a part, null if the request has none.<br>
	 */
	@Nullable
	public Part file(@NonNull String name) {
		return this.files.stream().filter(file -> file.name().equals(name)).findFirst().orElse(null);
	}

	/**
	 * The first file of a part.<br>
	 *
	 * @throws HttpError 400 if the request has none
	 */
	@NonNull
	public Part requireFile(@NonNull String name) {
		Part file = this.file(name);
		if (file == null) {
			throw HttpError.badRequest("Missing file: " + name);
		}
		return file;
	}

	/**
	 * An uploaded file, already stored in the blob store.<br>
	 *
	 * @param name The name of the form part
	 * @param fileName The file name the browser sent, without directories
	 */
	public record Part(@NonNull String name, @NonNull String fileName, @NonNull StoredBlob blob) {}

	/**
	 * What an upload published.<br>
	 *
	 * @param packageName The package, null for a generic repository
	 * @param version The version, null for a generic repository
	 * @param paths The paths of the stored files
	 * @param created Whether something was stored, false if the identical files were already stored
	 */
	public record Result(@Nullable String packageName, @Nullable String version, @NonNull List<String> paths, boolean created) {}
}
