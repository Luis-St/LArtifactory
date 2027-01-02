package net.luis.artifactory.scheduler;

import net.luis.artifactory.database.entity.JobRunEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.repository.RepositoryService;
import net.luis.artifactory.repository.RepositoryType;
import net.luis.artifactory.settings.*;
import net.luis.utils.io.database.Sql;
import net.luis.utils.io.database.SqlDatabase;
import net.luis.utils.io.database.exception.SqlException;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static net.luis.artifactory.database.Tables.*;

/**
 * Runs the registered {@link JobDefinition jobs} in their interval.<br>
 * A timer thread only starts the runs, every run gets a thread of its own, and the internal tasks have their own thread,
 * so a long job such as a backup never delays another job or the writing of the download statistics.
 * A job never runs twice at the same time, so there are never more job threads than jobs.<br>
 * Whether a job runs and its interval are instance settings, a change reschedules the job right away.<br>
 * The next run starts one interval after the previous run ended, so a slow run never overlaps the next one,
 * and a job never runs twice at the same time, a run that is due while the job still runs is skipped.<br>
 * The last run of every job is stored, so the schedule continues after a restart instead of running every job on startup.<br>
 */
public class JobScheduler implements AutoCloseable {
	
	private static final Logger LOGGER = LoggerFactory.getLogger(JobScheduler.class);
	public static final String SCHEDULE_TRIGGER = "schedule";
	/**
	 * Delay of the first run of a job after the start, so the jobs do not slow down the startup.<br>
	 */
	public static final Duration STARTUP_DELAY = Duration.ofMinutes(1);
	private static final int MAX_TEXT_LENGTH = 4000;
	private final SqlDatabase database;
	private final SettingsService settings;
	private final RepositorySettingsService repositorySettings;
	private final RepositoryService repositories;
	private final ScheduledExecutorService timer;
	private final ScheduledExecutorService internal;
	private final ExecutorService workers;
	private final Map<String, Job> jobs = new ConcurrentHashMap<>();
	private final Map<String, JobRunEntity> lastRuns = new ConcurrentHashMap<>();
	private volatile boolean started;
	private volatile boolean closed;
	
	public JobScheduler(@NonNull SqlDatabase database, @NonNull SettingsService settings, @NonNull RepositorySettingsService repositorySettings, @NonNull RepositoryService repositories) {
		this.database = Objects.requireNonNull(database, "Database must not be null");
		this.settings = Objects.requireNonNull(settings, "Settings must not be null");
		this.repositorySettings = Objects.requireNonNull(repositorySettings, "Repository settings must not be null");
		this.repositories = Objects.requireNonNull(repositories, "Repository service must not be null");
		this.timer = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("scheduler").daemon().factory());
		this.internal = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("scheduler-internal").daemon().factory());
		this.workers = Executors.newCachedThreadPool(Thread.ofPlatform().name("job-", 1).daemon().factory());
	}
	
	@Nullable
	private static String truncate(@Nullable String value) {
		return value == null || value.length() <= MAX_TEXT_LENGTH ? value : value.substring(0, MAX_TEXT_LENGTH);
	}
	
	/**
	 * The instance setting that enables a job.<br>
	 */
	@NonNull
	public static String enabledKey(@NonNull String job) {
		return "jobs." + job + ".enabled";
	}
	
	/**
	 * The instance setting with the interval of a job in minutes.<br>
	 */
	@NonNull
	public static String intervalKey(@NonNull String job) {
		return "jobs." + job + ".interval";
	}
	
	/**
	 * The repository setting of a job per repository that makes it only report what it would do, a job without one always does its work.<br>
	 */
	@NonNull
	public static String dryRunKey(@NonNull String job) {
		return "jobs." + job + ".dry-run";
	}
	
	/**
	 * Registers a job together with its settings, a job registered after {@link #start()} is scheduled right away.<br>
	 *
	 * @throws IllegalStateException If a job of the same name is registered
	 */
	@NonNull
	public JobDefinition register(@NonNull JobDefinition definition) {
		Objects.requireNonNull(definition, "Job definition must not be null");
		if (this.jobs.containsKey(definition.name())) {
			throw new IllegalStateException("Job " + definition.name() + " is already registered");
		}
		String group = "Jobs";
		Setting<Boolean> enabled = this.settings.register(Setting.flag(enabledKey(definition.name()), group, definition.label(), definition.description(), definition.enabled()));
		Setting<Long> interval = this.settings.register(Setting.number(intervalKey(definition.name()), group, definition.label() + " interval", "Minutes between the end of a run and the start of the next one",
			Math.clamp(definition.interval().toMinutes(), 1, JobDefinition.MAX_INTERVAL_MINUTES), 1, JobDefinition.MAX_INTERVAL_MINUTES, "minutes"));
		Setting<Boolean> repositoryEnabled = null;
		if (definition.perRepository()) {
			// The repository settings of a job can only be changed while the job is enabled for the instance
			repositoryEnabled = this.repositorySettings.register(Setting.flag(enabledKey(definition.name()), definition.label(), definition.label(), definition.description(), definition.repositoryEnabled()),
				() -> Boolean.TRUE.equals(this.settings.get(enabled)), definition.repositoryScope());
			for (Setting<?> setting : definition.repositorySettings()) {
				this.repositorySettings.register(setting, () -> Boolean.TRUE.equals(this.settings.get(enabled)), definition.scopeOf(setting));
			}
		}
		Job job = new Job(definition, enabled, interval, repositoryEnabled);
		this.jobs.put(definition.name(), job);
		this.settings.onChange(enabled, _ -> this.reschedule(job, Duration.ZERO));
		this.settings.onChange(interval, _ -> this.reschedule(job, Duration.ZERO));
		if (this.started) {
			this.reschedule(job, STARTUP_DELAY);
		}
		return definition;
	}
	
	/**
	 * Loads the last runs and schedules every enabled job, the first run of a job is due one interval after its last run.<br>
	 */
	public void start() throws SqlException {
		for (JobRunEntity run : this.database.from(JOB_RUNS).select().fetch()) {
			this.lastRuns.put(run.job(), run);
		}
		this.started = true;
		for (Job job : this.jobs.values()) {
			this.reschedule(job, STARTUP_DELAY);
		}
	}
	
	/**
	 * Runs a periodic internal task that is no job, e.g. writing buffered statistics, it is not shown to administrators.<br>
	 */
	public void every(@NonNull String name, @NonNull Duration interval, @NonNull Runnable task) {
		Objects.requireNonNull(task, "Task must not be null");
		this.internal.scheduleWithFixedDelay(() -> {
			try {
				task.run();
			} catch (Exception e) {
				LOGGER.error("Internal task {} failed", name, e);
			}
		}, interval.toMillis(), interval.toMillis(), TimeUnit.MILLISECONDS);
	}
	
	@NonNull
	public List<JobStatus> jobs() {
		return this.jobs.values().stream().sorted(Comparator.comparing(job -> job.definition.label())).map(this::status).toList();
	}
	
	@Nullable
	public JobStatus job(@NonNull String name) {
		Job job = this.jobs.get(name);
		return job == null ? null : this.status(job);
	}
	
	/**
	 * The repositories a job per repository is switched on for in their settings, whether the job runs for the instance or not, so an administrator sees what a run would cover.<br>
	 * Empty for a job that is not per repository or unknown, such a job is not switched on per repository.<br>
	 */
	@NonNull
	public List<JobRepository> repositories(@NonNull String name) throws SqlException {
		Job job = this.jobs.get(name);
		if (job == null || job.repositoryEnabled == null) {
			return List.of();
		}
		Setting<?> dryRun = job.definition.repositorySettings().stream().filter(setting -> setting.key().equals(dryRunKey(name))).findFirst().orElse(null);
		List<JobRepository> result = new ArrayList<>();
		for (RepositoryEntity repository : this.repositories.list()) {
			if (job.definition.repositoryScope().includes(RepositoryType.byId(repository.type()), this.repositories.classOf(repository.id()))
				&& Boolean.TRUE.equals(this.repositorySettings.get(repository.id(), job.repositoryEnabled))) {
				result.add(new JobRepository(repository.id(), repository.name(), repository.type(), dryRun == null ? null : !Boolean.FALSE.equals(this.repositorySettings.get(repository.id(), dryRun))));
			}
		}
		return result;
	}
	
	/**
	 * Whether a job is enabled for the instance, false for an unknown job.<br>
	 */
	public boolean isEnabled(@NonNull String name) {
		Job job = this.jobs.get(name);
		return job != null && Boolean.TRUE.equals(this.settings.get(job.enabled));
	}
	
	/**
	 * Whether a job is enabled for the instance and, for a job per repository, applies to the repository and is enabled for it.<br>
	 */
	public boolean isEnabledFor(@NonNull String name, @NonNull RepositoryEntity repository) throws SqlException {
		Job job = this.jobs.get(name);
		if (job == null || !Boolean.TRUE.equals(this.settings.get(job.enabled))) {
			return false;
		}
		if (job.repositoryEnabled == null) {
			return true;
		}
		return job.definition.repositoryScope().includes(RepositoryType.byId(repository.type()), this.repositories.classOf(repository.id()))
			&& Boolean.TRUE.equals(this.repositorySettings.get(repository.id(), job.repositoryEnabled));
	}
	
	/**
	 * Starts a run now, whether the job is enabled or not, the schedule of the job stays as it is.<br>
	 *
	 * @param trigger Who started the run, the name of the administrator
	 * @return false if the job is unknown or already running
	 */
	public boolean runNow(@NonNull String name, @NonNull String trigger) {
		Job job = this.jobs.get(name);
		if (job == null || this.closed || !job.running.compareAndSet(false, true)) {
			return false;
		}
		job.runningSince = Instant.now();
		try {
			this.workers.execute(() -> this.execute(job, trigger));
		} catch (RejectedExecutionException e) {
			job.runningSince = null;
			job.running.set(false);
			return false;
		}
		return true;
	}
	
	@Override
	public void close() {
		this.closed = true;
		this.timer.shutdownNow();
		this.internal.shutdownNow();
		this.workers.shutdownNow();
	}
	
	@NonNull
	private JobStatus status(@NonNull Job job) {
		boolean enabled = Boolean.TRUE.equals(this.settings.get(job.enabled));
		Instant runningSince = job.runningSince;
		return new JobStatus(job.definition, enabled, this.interval(job).toMinutes(), runningSince, runningSince == null ? job.nextRunAt : null, this.lastRuns.get(job.definition.name()));
	}
	
	@NonNull
	private Duration interval(@NonNull Job job) {
		Long minutes = this.settings.get(job.interval);
		return Duration.ofMinutes(minutes == null ? job.definition.interval().toMinutes() : minutes);
	}
	
	/**
	 * Schedules the next run of a job one interval after its last run ended, but not earlier than the given delay and not later than one interval from now.<br>
	 * A job that never ran runs after the given delay on startup and one interval from now after a change of its settings.<br>
	 */
	private void reschedule(@NonNull Job job, @NonNull Duration minimum) {
		Duration interval = this.interval(job);
		JobRunEntity last = this.lastRuns.get(job.definition.name());
		Duration delay;
		if (last == null) {
			delay = minimum.equals(STARTUP_DELAY) ? STARTUP_DELAY : interval;
		} else {
			Duration due = Duration.between(Instant.now(), last.finishedAt().plus(interval));
			delay = due.compareTo(minimum) < 0 ? minimum : due.compareTo(interval) > 0 ? interval : due;
		}
		this.schedule(job, delay);
	}
	
	private void schedule(@NonNull Job job, @NonNull Duration delay) {
		synchronized (job) {
			if (job.future != null) {
				job.future.cancel(false);
				job.future = null;
			}
			job.nextRunAt = null;
			// Every schedule starts a new generation, a run of an older generation does not schedule a further run
			long generation = ++job.generation;
			if (this.closed || !this.started || !Boolean.TRUE.equals(this.settings.get(job.enabled))) {
				return;
			}
			job.nextRunAt = Instant.now().plus(delay);
			try {
				job.future = this.timer.schedule(() -> this.workers.execute(() -> {
					if (job.running.compareAndSet(false, true)) {
						job.runningSince = Instant.now();
						this.execute(job, SCHEDULE_TRIGGER);
					}
					synchronized (job) {
						if (job.generation == generation) {
							this.schedule(job, this.interval(job));
						}
					}
				}), delay.toMillis(), TimeUnit.MILLISECONDS);
			} catch (RejectedExecutionException e) {
				job.nextRunAt = null;
			}
		}
	}
	
	/**
	 * Runs a job whose running flag the caller set and records the run.<br>
	 */
	private void execute(@NonNull Job job, @NonNull String trigger) {
		String name = job.definition.name();
		Instant start = Objects.requireNonNullElseGet(job.runningSince, Instant::now);
		String summary = null;
		String error = null;
		try {
			summary = job.definition.task().run(new JobContext(job.definition, trigger, this.settings, this.repositorySettings, this.repositories, job.repositoryEnabled));
			if (summary != null && !summary.isBlank()) {
				LOGGER.info("Job {} finished: {}", name, summary);
			}
		} catch (Throwable e) {
			error = Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName());
			LOGGER.error("Job {} failed", name, e);
		}
		JobRunEntity run = new JobRunEntity(name, start, Instant.now(), error == null, truncate(summary), truncate(error), trigger);
		this.lastRuns.put(name, run);
		try {
			this.database.inTransaction(transaction -> {
				transaction.from(JOB_RUNS).delete().where(Sql.equalTo(JOB_RUN_JOB, name)).execute();
				transaction.from(JOB_RUNS).insert(run).execute();
				return null;
			});
		} catch (Exception e) {
			LOGGER.warn("Failed to store the run of job {}", name, e);
		} finally {
			job.runningSince = null;
			job.running.set(false);
		}
	}
	
	private static final class Job {
		
		private final JobDefinition definition;
		private final Setting<Boolean> enabled;
		private final Setting<Long> interval;
		private final @Nullable Setting<Boolean> repositoryEnabled;
		private final AtomicBoolean running = new AtomicBoolean();
		private volatile @Nullable Instant runningSince;
		private volatile @Nullable Instant nextRunAt;
		private @Nullable ScheduledFuture<?> future;
		private long generation;
		
		private Job(@NonNull JobDefinition definition, @NonNull Setting<Boolean> enabled, @NonNull Setting<Long> interval, @Nullable Setting<Boolean> repositoryEnabled) {
			this.definition = definition;
			this.enabled = enabled;
			this.interval = interval;
			this.repositoryEnabled = repositoryEnabled;
		}
	}
}
