package net.luis.artifactory.handler.format;

import net.luis.artifactory.Services;
import net.luis.artifactory.auth.AccessLevel;
import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.repository.ArtifactService;
import net.luis.artifactory.repository.RepositoryType;
import org.jspecify.annotations.NonNull;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Generic repositories store arbitrary files under arbitrary paths.<br>
 */
public class GenericHandler extends PathRepositoryHandler {

	public GenericHandler(@NonNull Services services) {
		super(services);
	}

	@Override
	@NonNull
	public RepositoryType type() {
		return RepositoryType.GENERIC;
	}

	/**
	 * Stores one file at the path of the field {@code path}, the web ui sends every file of a folder upload as a request of its own.<br>
	 */
	@Override
	public Upload.@NonNull Result upload(@NonNull Upload upload) throws Exception {
		Upload.Part file = upload.requireFile("file");
		String path = requireValidPath(upload.requireField("path"));
		boolean stored = this.storeUpload(upload, path, file.blob());
		return new Upload.Result(null, null, List.of(path), stored);
	}

	/**
	 * Promotes a file or all files below a folder, generic repositories have no packages.<br>
	 * A caller that may only read a part of the folder promotes the files it can read, like a delete of a folder deletes the files the caller may delete.<br>
	 */
	@Override
	@NonNull
	protected List<PromotedVersion> plan(@NonNull Promotion promotion) throws Exception {
		String path = requireValidPath(promotion.path());
		String targetPath = promotion.targetPath() == null ? path : requireValidPath(promotion.targetPath());
		RepositoryEntity source = promotion.source().repository();
		FileEntity single = this.services.artifacts().get(source.name(), path);
		List<FileEntity> files = single != null ? List.of(single) : this.services.artifacts().list(source.name(), path + "/");
		List<PromotedFile> promoted = new ArrayList<>();
		for (FileEntity file : files) {
			if (promotion.source().allowsFile(AccessLevel.READ, file)) {
				String target = targetPath + file.path().substring(path.length());
				promoted.add(new PromotedFile(target, ArtifactService.blobOf(file), file.contentType(), null, null, file.metadata(), file, true));
			}
		}
		if (promoted.isEmpty()) {
			throw HttpError.notFound("No such file or folder " + path + " in repository " + source.name());
		}
		return List.of(new PromotedVersion(null, null, null, null, promoted, Map.of()));
	}
}
