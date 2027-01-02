package net.luis.artifactory.handler.admin;

import io.javalin.http.Context;
import io.javalin.openapi.*;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.Services;
import net.luis.artifactory.auth.Principal;
import net.luis.artifactory.backup.*;
import net.luis.artifactory.dto.request.BackupExportRequest;
import net.luis.artifactory.dto.request.BackupImportRequest;
import net.luis.artifactory.dto.request.BackupInspectRequest;
import net.luis.artifactory.dto.response.BackupListResponse;
import net.luis.artifactory.dto.response.BackupResponse;
import net.luis.artifactory.dto.response.ErrorResponse;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.http.Requests;
import net.luis.artifactory.repository.AuditService;
import org.jspecify.annotations.NonNull;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

/**
 * Exports, uploads, downloads and imports the archives of the backup directory, administrators only, because a full backup holds every secret of the instance.<br>
 */
public class BackupHandler {

	private final Services services;

	public BackupHandler(@NonNull Services services) {
		this.services = Objects.requireNonNull(services, "Services must not be null");
	}

	@NonNull
	private BackupResponse response(@NonNull BackupArchive archive) {
		return BackupResponse.of(archive, this.services.backups().progress(archive.id()));
	}

	@NonNull
	private BackupArchive require(@NonNull Context ctx) {
		BackupArchive archive = this.services.backups().get(ctx.pathParam("id"));
		if (archive == null) {
			throw HttpError.notFound("No such backup: " + ctx.pathParam("id"));
		}
		return archive;
	}

	@OpenApi(
		summary = "List the archives of the backup directory (admin)",
		description = "Exports, scheduled backups and uploads, the newest first, with the progress of a running export or import and the report of the last import",
		operationId = "listBackups",
		path = "/api/backups",
		methods = HttpMethod.GET,
		tags = "Backup",
		responses = @OpenApiResponse(status = "200", content = @OpenApiContent(from = BackupListResponse.class))
	)
	public void list(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		List<BackupResponse> archives = this.services.backups().list().stream().map(this::response).toList();
		ctx.json(new BackupListResponse(this.services.backups().directory().toString(), this.services.config().backupPassphrase() != null, archives));
	}

	@OpenApi(
		summary = "Get an archive of the backup directory (admin)",
		operationId = "getBackup",
		path = "/api/backups/{id}",
		methods = HttpMethod.GET,
		tags = "Backup",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = BackupResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void get(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		ctx.json(this.response(this.require(ctx)));
	}

	@OpenApi(
		summary = "Export the instance or repositories into the backup directory (admin)",
		description = "The archive is written in the background, the response is the queued archive, poll GET /api/backups/{id} until its status is completed or failed. "
			+ "A full backup holds every user, token hash, secret and the password pepper, it needs a passphrase or confirmUnencrypted. "
			+ "Recorded in the audit log",
		operationId = "createBackup",
		path = "/api/backups",
		methods = HttpMethod.POST,
		tags = "Backup",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = BackupExportRequest.class)),
		responses = {
			@OpenApiResponse(status = "202", content = @OpenApiContent(from = BackupResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void create(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		BackupExportRequest body = ctx.bodyAsClass(BackupExportRequest.class);
		String kind = Objects.requireNonNullElse(body.kind(), BackupManifest.FULL).strip();
		List<String> repositories = Objects.requireNonNullElse(body.repositories(), List.<String>of()).stream().map(String::strip).filter(name -> !name.isEmpty()).distinct().toList();
		if (BackupManifest.REPOSITORIES.equals(kind)) {
			Set<String> references = new LinkedHashSet<>();
			for (String name : repositories) {
				RepositoryEntity repository = this.services.repositories().resolve(name);
				if (repository == null) {
					throw HttpError.badRequest("No such repository: " + name);
				}
				references.add(repository.reference());
			}
			repositories = List.copyOf(references);
		}
		BackupOptions defaults = BackupOptions.DEFAULT;
		BackupOptions options = new BackupOptions(Objects.requireNonNullElse(body.includeAudit(), defaults.includeAudit()), Objects.requireNonNullElse(body.includeStatistics(), defaults.includeStatistics()),
			Objects.requireNonNullElse(body.includeCache(), defaults.includeCache()), Objects.requireNonNullElse(body.includeGrants(), defaults.includeGrants()));
		String passphrase = this.services.backups().passphrase(body.passphrase(), Boolean.TRUE.equals(body.useServerPassphrase()));
		BackupArchive archive = this.services.backups().export(new ExportRequest(kind, BackupManifest.FULL.equals(kind) ? List.of() : repositories, options, passphrase,
			Boolean.TRUE.equals(body.confirmUnencrypted())), principal.username());
		this.services.audit().record(principal.username(), AuditService.BACKUP_EXPORT, null, archive.id(), Requests.clientIp(ctx, this.services.config()),
			"started: " + (archive.repositories().isEmpty() ? "full backup" : "repositories " + String.join(", ", archive.repositories())) + (passphrase == null ? "" : ", encrypted"));
		ctx.status(202).json(this.response(archive));
	}

	@OpenApi(
		summary = "Estimate the size of an export (admin)",
		description = "The size of the blobs an export with the same body would write and the free space of the backup directory, an export that does not fit fails right at its start",
		operationId = "estimateBackup",
		path = "/api/backups/estimate",
		methods = HttpMethod.POST,
		tags = "Backup",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = BackupExportRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = BackupService.Estimate.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void estimate(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		BackupExportRequest body = ctx.bodyAsClass(BackupExportRequest.class);
		String kind = Objects.requireNonNullElse(body.kind(), BackupManifest.FULL).strip();
		List<String> repositories = Objects.requireNonNullElse(body.repositories(), List.<String>of()).stream().map(String::strip).filter(name -> !name.isEmpty()).distinct().toList();
		BackupOptions options = new BackupOptions(true, true, Boolean.TRUE.equals(body.includeCache()), true);
		ctx.json(this.services.backups().estimate(new ExportRequest(kind, BackupManifest.FULL.equals(kind) ? List.of() : repositories, options, null, true)));
	}

	@OpenApi(
		summary = "Delete an archive of the backup directory (admin)",
		operationId = "deleteBackup",
		path = "/api/backups/{id}",
		methods = HttpMethod.DELETE,
		tags = "Backup",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "204"),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void delete(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		BackupArchive archive = this.require(ctx);
		this.services.backups().delete(archive.id());
		this.services.audit().record(principal.username(), AuditService.BACKUP_DELETE, null, archive.id(), Requests.clientIp(ctx, this.services.config()), archive.fileName());
		ctx.status(204);
	}

	@OpenApi(
		summary = "Download an archive of the backup directory (admin)",
		description = "Also accepts a download ticket of an administrator from POST /api/downloads, so the web ui downloads with a plain link. Recorded in the audit log",
		operationId = "downloadBackup",
		path = "/api/backups/{id}/download",
		methods = HttpMethod.GET,
		tags = "Backup",
		pathParams = @OpenApiParam(name = "id", required = true),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(type = "application/octet-stream")),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void download(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdminDownload(ctx);
		BackupArchive archive = this.require(ctx);
		Path file = this.services.backups().file(archive.id());
		this.services.audit().record(principal.username(), AuditService.BACKUP_DOWNLOAD, null, archive.id(), Requests.clientIp(ctx, this.services.config()), archive.fileName());
		ctx.header("Content-Disposition", "attachment; filename=\"" + archive.fileName() + "\"");
		ctx.header("Content-Length", String.valueOf(Files.size(file)));
		ctx.header("Cache-Control", "no-store");
		ctx.contentType("application/octet-stream");
		if (Requests.isHead(ctx)) {
			return;
		}
		ctx.result(Files.newInputStream(file));
	}

	@OpenApi(
		summary = "Upload an archive into the backup directory (admin)",
		description = "The body is the archive itself (application/octet-stream), streamed to disk. The maximum upload size of artifacts does not apply, the free space of the disk does. "
			+ "An archive that is not encrypted is checked right away, an encrypted one when it is inspected or imported. Import it afterward with POST /api/backups/{id}/import",
		operationId = "uploadBackup",
		path = "/api/backups/upload",
		methods = HttpMethod.POST,
		tags = "Backup",
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(type = "application/octet-stream")),
		responses = {
			@OpenApiResponse(status = "201", content = @OpenApiContent(from = BackupResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "507", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void upload(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		BackupArchive archive;
		try (InputStream input = ctx.bodyInputStream()) {
			archive = this.services.backups().upload(input, ctx.req().getContentLengthLong(), principal.username());
		}
		this.services.audit().record(principal.username(), AuditService.BACKUP_UPLOAD, null, archive.id(), Requests.clientIp(ctx, this.services.config()), archive.size() + " bytes"
			+ (archive.encrypted() ? ", encrypted" : ""));
		ctx.status(201).json(this.response(archive));
	}

	@OpenApi(
		summary = "Read the manifest of an encrypted archive (admin)",
		description = "Decrypts the start of the archive with the passphrase and keeps its manifest, so the repositories of an encrypted upload can be selected for an import. The passphrase is not stored",
		operationId = "inspectBackup",
		path = "/api/backups/{id}/inspect",
		methods = HttpMethod.POST,
		tags = "Backup",
		pathParams = @OpenApiParam(name = "id", required = true),
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = BackupInspectRequest.class)),
		responses = {
			@OpenApiResponse(status = "200", content = @OpenApiContent(from = BackupResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void inspect(@NonNull Context ctx) throws Exception {
		this.services.auth().requireAdmin(ctx);
		BackupArchive archive = this.require(ctx);
		BackupInspectRequest body = ctx.bodyAsClass(BackupInspectRequest.class);
		ctx.json(this.response(this.services.backups().inspect(archive.id(), this.services.backups().passphrase(body.passphrase(), Boolean.TRUE.equals(body.useServerPassphrase())))));
	}

	@OpenApi(
		summary = "Import an archive of the backup directory (admin)",
		description = "mode full restores the whole instance from a full backup, it is meant for an empty instance and replaces a non empty one only with confirm. "
			+ "mode repositories imports repositories of any archive, conflict decides about existing names: skip, rename (suffix -imported) or replace (same type and class only), "
			+ "grants are only imported for the users and groups of grantSubjects. "
			+ "The import runs in the background, poll GET /api/backups/{id} for its report in lastImport. Recorded in the audit log",
		operationId = "importBackup",
		path = "/api/backups/{id}/import",
		methods = HttpMethod.POST,
		tags = "Backup",
		pathParams = @OpenApiParam(name = "id", required = true),
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = BackupImportRequest.class)),
		responses = {
			@OpenApiResponse(status = "202", content = @OpenApiContent(from = BackupResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void startImport(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		BackupArchive archive = this.require(ctx);
		BackupImportRequest body = ctx.bodyAsClass(BackupImportRequest.class);
		String mode = Objects.requireNonNullElse(body.mode(), BackupManifest.REPOSITORIES).strip();
		List<String> repositories = Objects.requireNonNullElse(body.repositories(), List.<String>of()).stream().map(String::strip).filter(name -> !name.isEmpty()).distinct().toList();
		List<String> grantSubjects = Objects.requireNonNullElse(body.grantSubjects(), List.<String>of()).stream().map(String::strip).filter(subject -> !subject.isEmpty()).distinct().toList();
		ImportRequest request = new ImportRequest(mode, repositories, Objects.requireNonNullElse(body.conflict(), ImportRequest.SKIP).strip(), Objects.requireNonNullElse(body.includeGrants(), true),
			grantSubjects, Boolean.TRUE.equals(body.confirm()), this.services.backups().passphrase(body.passphrase(), Boolean.TRUE.equals(body.useServerPassphrase())));
		BackupArchive started = this.services.backups().startImport(archive.id(), request, principal.username());
		this.services.audit().record(principal.username(), AuditService.BACKUP_IMPORT, null, archive.id(), Requests.clientIp(ctx, this.services.config()),
			"started: " + (BackupManifest.FULL.equals(mode) ? "full restore" + (request.confirm() ? ", confirmed" : "") : "repositories " + (repositories.isEmpty() ? "all" : String.join(", ", repositories))
				+ ", conflict " + request.conflict()));
		ctx.status(202).json(this.response(started));
	}

	@OpenApi(
		summary = "Verify an archive of the backup directory (admin)",
		description = "Reads the whole archive in the background without importing it: decrypts it, compares every blob with its sha256 and counts the rows of every table against the manifest. "
			+ "Poll GET /api/backups/{id} for the result in lastVerify. Recorded in the audit log",
		operationId = "verifyBackup",
		path = "/api/backups/{id}/verify",
		methods = HttpMethod.POST,
		tags = "Backup",
		pathParams = @OpenApiParam(name = "id", required = true),
		requestBody = @OpenApiRequestBody(content = @OpenApiContent(from = BackupInspectRequest.class)),
		responses = {
			@OpenApiResponse(status = "202", content = @OpenApiContent(from = BackupResponse.class)),
			@OpenApiResponse(status = "400", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "404", content = @OpenApiContent(from = ErrorResponse.class)),
			@OpenApiResponse(status = "409", content = @OpenApiContent(from = ErrorResponse.class))
		}
	)
	public void verify(@NonNull Context ctx) throws Exception {
		Principal principal = this.services.auth().requireAdmin(ctx);
		BackupArchive archive = this.require(ctx);
		String body = ctx.body();
		BackupInspectRequest request = body.isBlank() ? new BackupInspectRequest(null, null) : ctx.bodyAsClass(BackupInspectRequest.class);
		String passphrase = this.services.backups().passphrase(request.passphrase(), Boolean.TRUE.equals(request.useServerPassphrase()));
		ctx.status(202).json(this.response(this.services.backups().startVerify(archive.id(), passphrase, principal.username())));
	}
}
