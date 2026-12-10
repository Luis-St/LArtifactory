package net.luis.artifactory.scheduler;

import net.luis.artifactory.settings.RepositoryScope;
import net.luis.artifactory.settings.Setting;
import org.jspecify.annotations.NonNull;

import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

/**
 * A job the {@link JobScheduler} runs in an interval.<br>
 * Registering a job registers its instance settings {@code jobs.{name}.enabled} and {@code jobs.{name}.interval} (in minutes),
 * and for a job {@linkplain Builder#perRepository(boolean, Setting[]) per repository} the repository setting {@code jobs.{name}.enabled}
 * and the further repository settings of the job, which can be changed while the job is enabled for the instance.<br>
 * A job per repository can be limited to a {@linkplain Builder#appliesTo(RepositoryScope) scope} of repositories, its repository settings then only appear
 * for and only apply to the repositories of the scope, and a single repository setting can be limited further with {@link Builder#repositorySetting(Setting, RepositoryScope)}.<br>
 *
 * @param name The unique name, lowercase words separated by dashes, e.g. {@code maintenance}
 * @param label The name shown by the ui
 * @param description What the job does
 * @param interval The default interval between two runs, the end of a run to the start of the next one
 * @param enabled Whether the job runs by default
 * @param perRepository Whether the job can be enabled and configured per repository
 * @param repositoryEnabled Whether a job per repository is enabled for a repository by default
 * @param repositorySettings The further repository settings of a job per repository
 * @param repositoryScope The repositories a job per repository applies to
 * @param settingScopes The narrower scopes of single repository settings by key, a setting without one has the scope of the job
 * @param task The work of the job
 */
public record JobDefinition(
	@NonNull String name,
	@NonNull String label,
	@NonNull String description,
	@NonNull Duration interval,
	boolean enabled,
	boolean perRepository,
	boolean repositoryEnabled,
	@NonNull List<Setting<?>> repositorySettings,
	@NonNull RepositoryScope repositoryScope,
	@NonNull Map<String, RepositoryScope> settingScopes,
	@NonNull JobTask task
) {
	
	public static final Pattern NAME_PATTERN = Pattern.compile("[a-z0-9]+(-[a-z0-9]+)*");
	/**
	 * The longest interval, a week.<br>
	 */
	public static final long MAX_INTERVAL_MINUTES = 7 * 24 * 60;
	
	public JobDefinition {
		Objects.requireNonNull(name, "Name must not be null");
		Objects.requireNonNull(label, "Label must not be null");
		Objects.requireNonNull(description, "Description must not be null");
		Objects.requireNonNull(interval, "Interval must not be null");
		Objects.requireNonNull(repositoryScope, "Repository scope must not be null");
		Objects.requireNonNull(task, "Task must not be null");
		repositorySettings = List.copyOf(repositorySettings);
		settingScopes = Map.copyOf(settingScopes);
		if (name.length() > 48 || !NAME_PATTERN.matcher(name).matches()) {
			throw new IllegalArgumentException("Invalid job name '" + name + "', allowed: " + NAME_PATTERN.pattern());
		}
		if (interval.toMinutes() < 1 || interval.toMinutes() > MAX_INTERVAL_MINUTES) {
			throw new IllegalArgumentException("The interval of a job must be between 1 minute and a week");
		}
		if (!perRepository && !repositorySettings.isEmpty()) {
			throw new IllegalArgumentException("Only a job per repository has repository settings");
		}
		if (!perRepository && !repositoryScope.equals(RepositoryScope.ALL)) {
			throw new IllegalArgumentException("Only a job per repository applies to a scope of repositories");
		}
		Set<String> keys = new HashSet<>();
		repositorySettings.forEach(setting -> keys.add(setting.key()));
		for (Map.Entry<String, RepositoryScope> entry : settingScopes.entrySet()) {
			if (!keys.contains(entry.getKey())) {
				throw new IllegalArgumentException("The scope of " + entry.getKey() + " belongs to no repository setting of the job");
			}
			// Throws if the setting would apply to no repository of the job
			repositoryScope.intersect(entry.getValue());
		}
	}
	
	/**
	 * The repositories a repository setting of the job applies to, the scope of the job narrowed by the scope of the setting.<br>
	 */
	@NonNull
	public RepositoryScope scopeOf(@NonNull Setting<?> setting) {
		RepositoryScope scope = this.settingScopes.get(setting.key());
		return scope == null ? this.repositoryScope : this.repositoryScope.intersect(scope);
	}
	
	@NonNull
	public static Builder builder(@NonNull String name, @NonNull String label, @NonNull JobTask task) {
		return new Builder(name, label, task);
	}
	
	public static final class Builder {
		
		private final String name;
		private final String label;
		private final JobTask task;
		private final List<Setting<?>> repositorySettings = new ArrayList<>();
		private final Map<String, RepositoryScope> settingScopes = new HashMap<>();
		private RepositoryScope repositoryScope = RepositoryScope.ALL;
		private String description = "";
		private Duration interval = Duration.ofHours(1);
		private boolean enabled = true;
		private boolean perRepository;
		private boolean repositoryEnabled;
		
		private Builder(@NonNull String name, @NonNull String label, @NonNull JobTask task) {
			this.name = Objects.requireNonNull(name, "Name must not be null");
			this.label = Objects.requireNonNull(label, "Label must not be null");
			this.task = Objects.requireNonNull(task, "Task must not be null");
		}
		
		@NonNull
		public Builder description(@NonNull String description) {
			this.description = Objects.requireNonNull(description, "Description must not be null");
			return this;
		}
		
		/**
		 * The default interval, administrators can change it in the settings.<br>
		 */
		@NonNull
		public Builder interval(@NonNull Duration interval) {
			this.interval = Objects.requireNonNull(interval, "Interval must not be null");
			return this;
		}
		
		/**
		 * Whether the job runs by default, administrators can change it in the settings.<br>
		 */
		@NonNull
		public Builder enabled(boolean enabled) {
			this.enabled = enabled;
			return this;
		}
		
		/**
		 * Makes the job configurable per repository, {@link JobContext#repositories()} returns the repositories it is enabled for.<br>
		 *
		 * @param enabledByDefault Whether the job is enabled for a repository that was not configured
		 * @param settings Further settings of the job per repository, read with {@link JobContext#repositorySetting(String, Setting)}
		 */
		@NonNull
		public Builder perRepository(boolean enabledByDefault, @NonNull Setting<?> @NonNull ... settings) {
			this.perRepository = true;
			this.repositoryEnabled = enabledByDefault;
			this.repositorySettings.addAll(Arrays.asList(settings));
			return this;
		}
		
		/**
		 * Limits a job per repository to a scope of repositories, e.g. to local OCI repositories.<br>
		 * Its repository settings only appear for the repositories of the scope and {@link JobContext#repositories()} only returns repositories of the scope.<br>
		 */
		@NonNull
		public Builder appliesTo(@NonNull RepositoryScope scope) {
			this.repositoryScope = Objects.requireNonNull(scope, "Scope must not be null");
			return this;
		}
		
		/**
		 * Adds a further repository setting that only applies to a part of the repositories of the job, e.g. the snapshot settings to Maven repositories.<br>
		 * Requires {@link #perRepository(boolean, Setting[])}.<br>
		 */
		@NonNull
		public Builder repositorySetting(@NonNull Setting<?> setting, @NonNull RepositoryScope scope) {
			Objects.requireNonNull(setting, "Setting must not be null");
			this.repositorySettings.add(setting);
			this.settingScopes.put(setting.key(), Objects.requireNonNull(scope, "Scope must not be null"));
			return this;
		}
		
		@NonNull
		public JobDefinition build() {
			return new JobDefinition(this.name, this.label, this.description, this.interval, this.enabled, this.perRepository, this.repositoryEnabled, this.repositorySettings, this.repositoryScope,
				this.settingScopes, this.task);
		}
	}
}
