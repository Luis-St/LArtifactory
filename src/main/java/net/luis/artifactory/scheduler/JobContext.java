package net.luis.artifactory.scheduler;

import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.database.entity.RepositorySettingEntity;
import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryService;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.settings.*;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

import java.util.*;

/**
 * What a {@link JobTask} gets for one run: its trigger, the settings and the repositories it is enabled for.<br>
 */
public final class JobContext {
	
	private final JobDefinition job;
	private final String trigger;
	private final SettingsService settings;
	private final RepositorySettingsService repositorySettings;
	private final RepositoryService repositories;
	private final @Nullable Setting<Boolean> repositoryEnabled;
	
	JobContext(@NonNull JobDefinition job, @NonNull String trigger, @NonNull SettingsService settings, @NonNull RepositorySettingsService repositorySettings, @NonNull RepositoryService repositories, @Nullable Setting<Boolean> repositoryEnabled) {
		this.job = Objects.requireNonNull(job, "Job must not be null");
		this.trigger = Objects.requireNonNull(trigger, "Trigger must not be null");
		this.settings = Objects.requireNonNull(settings, "Settings must not be null");
		this.repositorySettings = Objects.requireNonNull(repositorySettings, "Repository settings must not be null");
		this.repositories = Objects.requireNonNull(repositories, "Repository service must not be null");
		this.repositoryEnabled = repositoryEnabled;
	}
	
	@NonNull
	public JobDefinition job() {
		return this.job;
	}
	
	/**
	 * What started the run, {@link JobScheduler#SCHEDULE_TRIGGER} or the name of the administrator that started it.<br>
	 */
	@NonNull
	public String trigger() {
		return this.trigger;
	}
	
	@Nullable
	public <T> T setting(@NonNull Setting<T> setting) {
		return this.settings.get(setting);
	}
	
	@Nullable
	public <T> T repositorySetting(@NonNull String repository, @NonNull Setting<T> setting) throws SqlException {
		return this.repositorySettings.get(repository, setting);
	}
	
	/**
	 * The stored text of a setting of a repository as it was written, null if the setting has its default value.<br>
	 * Unlike {@link #repositorySetting(String, Setting)} a stored value that no longer fits the setting is returned as it is instead of the default value,
	 * so a job can refuse to run on it rather than silently use the default.<br>
	 */
	@Nullable
	public String storedRepositorySetting(@NonNull String repository, @NonNull Setting<?> setting) throws SqlException {
		RepositorySettingEntity entity = this.repositorySettings.stored(repository).get(setting.key());
		return entity == null ? null : entity.value();
	}
	
	/**
	 * Whether the job is enabled for a repository, always true for a job that is not per repository.<br>
	 * A job per repository is never enabled for a repository outside its {@linkplain JobDefinition#repositoryScope() scope}, whatever is stored for it.<br>
	 */
	public boolean isEnabledFor(@NonNull String repository) throws SqlException {
		if (this.repositoryEnabled == null) {
			return true;
		}
		RepositoryEntity entity = this.repositories.get(repository);
		return entity != null && this.isEnabledFor(entity);
	}
	
	private boolean isEnabledFor(@NonNull RepositoryEntity repository) throws SqlException {
		if (this.repositoryEnabled == null) {
			return true;
		}
		if (!this.job.repositoryScope().includes(RepositoryType.byId(repository.type()), this.repositories.classOf(repository.name()))) {
			return false;
		}
		return Boolean.TRUE.equals(this.repositorySettings.get(repository.name(), this.repositoryEnabled));
	}
	
	/**
	 * The repositories the job is enabled for, all repositories for a job that is not per repository.<br>
	 * A job per repository with a {@linkplain JobDefinition#repositoryScope() repository scope} only gets the repositories in its scope.<br>
	 */
	@NonNull
	public List<RepositoryEntity> repositories() throws SqlException {
		List<RepositoryEntity> result = new ArrayList<>();
		for (RepositoryEntity repository : this.repositories.list()) {
			if (this.isEnabledFor(repository)) {
				result.add(repository);
			}
		}
		return result;
	}
	
	/**
	 * Whether a repository stores its own artifacts, proxies an upstream or aggregates other repositories.<br>
	 */
	@NonNull
	public RepositoryClass classOf(@NonNull RepositoryEntity repository) throws SqlException {
		return this.repositories.classOf(repository.name());
	}
	
	/**
	 * Whether the run should stop early, the scheduler interrupts running jobs when the server stops.<br>
	 */
	public boolean cancelled() {
		return Thread.currentThread().isInterrupted();
	}
}
