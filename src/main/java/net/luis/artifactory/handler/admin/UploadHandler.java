package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import io.javalin.openapi.*;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.auth.RepositoryAccess;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.dto.response.UploadResponse;
import net.luis.artifactory.handler.format.RepositoryDispatcher;
import net.luis.artifactory.handler.format.Upload;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.storage.StoredBlob;
import org.jspecify.annotations.NonNull;

import java.io.InputStream;
import java.time.Instant;
import java.util.*;

/**
 * Publishes the uploads of the web ui, which can not speak the protocols of the package clients, with the validation and storage of these protocols.<br>
 */
public class UploadHandler {

	private final Services services;
	private final RepositoryDispatcher dispatcher;

	public UploadHandler(@NonNull Services services, @NonNull RepositoryDispatcher dispatcher) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
		this.dispatcher = Objects.requireNonNull(dispatcher, "Dispatcher must not be null");
	}

	@OpenApi(
		summary = "Upload artifacts to a local repository without a package client (web ui)",
		description = "A multipart/form-data request that publishes one version (or for generic repositories one file) like the protocol of the type. "
			+ "Fields per type: maven file, pom, extra0 with extra0.classifier and extra0.extension, groupId, artifactId, version and packaging (read from the pom or the pom.properties of the jar if missing, "
			+ "a minimal pom is generated without pom); generic file and path; pypi, npm (tag), nuget, cargo file; oci file (a docker save or OCI layout tarball), image and tags; "
			+ "debian file, distribution and component; go zip, module, version and optionally mod and info. 201 if something was stored, 200 if the identical files were already stored",
		operationId = "upload",
		path = "/api/repositories/{name}/upload",
		methods = HttpMethod.POST,
		tags = "Repositories",
		pathParams = @OpenApiParam(name = "name", required = true),
		responses = {
			@OpenApiResponse(status = "201", content = @OpenApiContent(from = UploadResponse.class)),
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = UploadResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "403", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "405", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "413", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "507", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void upload(@NonNull Context ctx) throws Exception {
		RepositoryEntity repository = this.services.repositories().get(ctx.pathParam("name"));
		if (repository == null) {
			throw HttpError.notFound("No such repository: " + ctx.pathParam("name"));
		}
		RepositoryAccess access = this.services.auth().authorizeAny(ctx, repository, AccessLevel.WRITE, "Basic realm=\"" + repository.name() + "\"");
		if (this.services.repositories().classOf(repository.name()) != RepositoryClass.LOCAL) {
			throw HttpError.of(405, "Can not upload to a remote or virtual repository, they are read only");
		}
		if (!ctx.isMultipartFormData()) {
			throw HttpError.badRequest("Expected a multipart/form-data upload");
		}
		// A declared size beyond the storage quota is rejected before the body is read, every stored file is checked again with its real size
		this.services.artifacts().requireQuota(repository.name(), null, ctx.req().getContentLengthLong());

		Map<String, String> fields = new HashMap<>();
		Map<String, List<UploadedFile>> uploaded;
		try {
			ctx.formParamMap().forEach((name, values) -> {
				if (!values.isEmpty()) {
					fields.put(name, values.getFirst());
				}
			});
			uploaded = ctx.uploadedFileMap();
		} catch (RuntimeException e) {
			throw HttpError.of(413, "The upload is not a valid multipart request or larger than the maximum upload size: " + Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()));
		}
		List<Upload.Part> files = new ArrayList<>();
		try {
			for (Map.Entry<String, List<UploadedFile>> entry : uploaded.entrySet()) {
				for (UploadedFile file : entry.getValue()) {
					StoredBlob blob;
					try (InputStream input = file.content()) {
						blob = this.services.artifacts().upload(input);
					}
					String name = Objects.requireNonNullElse(file.filename(), entry.getKey());
					files.add(new Upload.Part(entry.getKey(), name.substring(Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\')) + 1), blob));
				}
			}
			RepositoryType type = Objects.requireNonNull(RepositoryType.byId(repository.type()));
			Upload.Result result;
			try {
				result = this.dispatcher.handler(type).upload(new Upload(access, fields, files));
			} catch (HttpError e) {
				// The format errors are json for the clients of the format, the management api answers its own error object
				throw e.contentType() != null && !"text/plain".equals(e.contentType()) ? HttpError.of(e.status(), e.getMessage()) : e;
			}
			ctx.status(result.created() ? 201 : 200).json(new UploadResponse(repository.name(), result.packageName(), result.version(), result.paths(), result.created()));
		} finally {
			// Blobs a stored file references are kept, the others (a rejected upload, an image tarball once its layers were imported) are removed
			this.services.artifacts().releaseBlobs(files.stream().map(file -> new FileEntity(repository.name(), "", null, null, file.blob().size(), file.blob().sha256(),
				file.blob().sha1(), file.blob().md5(), file.blob().sha512(), "", null, Instant.now(), null)).toList());
		}
	}
}
