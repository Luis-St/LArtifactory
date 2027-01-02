# LArtifactory
Artifact repository server built with Java 25, Javalin, HikariCP, Log4j2 and LUtils.
It hosts packages for Maven/Gradle, PyPI, npm, NuGet, Cargo, Go modules, Docker/OCI images, Debian (apt) and generic files with token based authentication.
## Requirements

- JDK 25
- PostgreSQL (or adapt the JDBC driver in `gradle/libs.versions.toml`)

## Configuration
All configuration is read from environment variables:

| Variable                                   | Default                                        | Description                                                                                |
|--------------------------------------------|------------------------------------------------|--------------------------------------------------------------------------------------------|
| `ARTIFACTORY_PORT`                         | `8080`                                         | HTTP port                                                                                  |
| `ARTIFACTORY_BASE_URL`                     | derived from the request                       | Public url used in generated links (e.g. `https://repo.example.com`)                       |
| `ARTIFACTORY_HOST_REPOSITORIES`            |                                                | Serve repositories at the root of a host, e.g. `npm.example.com=npm-local`                 |
| `ARTIFACTORY_TRUST_PROXY`                  | `false`                                        | Honor `X-Forwarded-For/Proto/Host/Prefix` (only enable behind a trusted proxy)             |
| `ARTIFACTORY_ENABLE_API_DOCS`              | `false`                                        | Serve the (unauthenticated) OpenAPI spec and Swagger UI                                    |
| `ARTIFACTORY_STORAGE_PATH`                 | `data`                                         | Directory of the default storage location, the pepper and generated keys                   |
| `ARTIFACTORY_TEMP_PATH`                    | `<storage>/tmp`                                | Local directory of temporary files, see [Temporary files](#temporary-files)                |
| `ARTIFACTORY_MAX_UPLOAD_SIZE_MB`           | `1024`                                         | Maximum size of a single artifact                                                          |
| `ARTIFACTORY_MAX_BUFFERED_UPLOAD_SIZE_MB`  | `256`                                          | Maximum size of an npm or Cargo publish request, these are parsed in memory                |
| `ARTIFACTORY_ADMIN_USERNAME`               | `admin`                                        | Name of the initial administrator                                                          |
| `ARTIFACTORY_ADMIN_PASSWORD`               | generated into `<storage>/initial-admin-password` | Password of the initial administrator (only used if no user exists yet)                 |
| `ARTIFACTORY_LOGIN_MAX_FAILURES`           | `10`                                           | Failed password logins per client address and user before the login is locked              |
| `ARTIFACTORY_LOGIN_LOCKOUT_MINUTES`        | `15`                                           | Duration of a login lockout                                                                |
| `ARTIFACTORY_SESSION_HOURS`                | `12`                                           | Lifetime of a web ui session                                                               |
| `ARTIFACTORY_SESSION_REMEMBER_DAYS`        | `30`                                           | Lifetime of a web ui session with "keep me signed in"                                      |
| `ARTIFACTORY_NPM_TOKEN_DAYS`               | `90`                                           | Lifetime of tokens created by `npm login`, `0` for no expiry                               |
| `ARTIFACTORY_PASSWORD_PEPPER`              | generated into `<storage>/pepper`              | Server secret mixed into password hashes, at least 32 characters (or `base64:` + 32 bytes) |
| `ARTIFACTORY_MAIL_CODE_MINUTES`            | `10`                                           | Lifetime of sign in codes and email verification codes sent by mail                        |
| `ARTIFACTORY_PASSWORD_RESET_MINUTES`       | `30`                                           | Lifetime of a password reset link                                                          |
| `ARTIFACTORY_DEBIAN_SIGNING_KEY`           | generated into `<storage>`                     | Armored OpenPGP secret key or the path of a file, signs the Debian indexes                 |
| `ARTIFACTORY_DEBIAN_SIGNING_PASSPHRASE`    |                                                | Passphrase of `ARTIFACTORY_DEBIAN_SIGNING_KEY` if it is protected                          |
| `ARTIFACTORY_DEBIAN_ARCHITECTURES`         | `amd64,arm64,armhf,i386,ppc64el,riscv64,s390x` | Architectures every Debian distribution has an index for                                   |
| `ARTIFACTORY_MAVEN_SIGNING_KEY`            | generated into `<storage>`                     | Armored OpenPGP secret key or the path of a file, signs Maven artifacts, see [Signatures](#signatures) |
| `ARTIFACTORY_MAVEN_SIGNING_PASSPHRASE`     |                                                | Passphrase of `ARTIFACTORY_MAVEN_SIGNING_KEY` if it is protected                           |
| `ARTIFACTORY_SMTP_HOST`                    | mail disabled                                  | SMTP server for codes, email verification, password recovery and notifications             |
| `ARTIFACTORY_SMTP_PORT`                    | default port of the security mode              | `587` for `STARTTLS`, `465` for `IMPLICIT_TLS`, `25` for `PLAINTEXT`                       |
| `ARTIFACTORY_SMTP_SECURITY`                | `STARTTLS`                                     | `STARTTLS` (required, not opportunistic), `IMPLICIT_TLS` or `PLAINTEXT`                    |
| `ARTIFACTORY_SMTP_USERNAME`                |                                                | SMTP user, no authentication without it                                                    |
| `ARTIFACTORY_SMTP_PASSWORD`                |                                                | SMTP password                                                                              |
| `ARTIFACTORY_SMTP_FROM`                    | required with `ARTIFACTORY_SMTP_HOST`          | Sender, an address or `Name <address>`                                                     |
| `ARTIFACTORY_MAINTENANCE_INTERVAL_MINUTES` | `60`                                           | Default interval of the maintenance job, see [Runtime settings](#runtime-settings)         |
| `ARTIFACTORY_REMOTE_METADATA_TTL_MINUTES`  | `30`                                           | Age after which a remote repository fetches metadata and index files again, `0` always     |
| `ARTIFACTORY_AUDIT_RETENTION_DAYS`         | `365`                                          | Age after which audit log entries are deleted by the maintenance job, `0` keeps them       |
| `ARTIFACTORY_BACKUP_PATH`                  | `<storage>/backups`                            | Directory of the backup archives, see [Backup and restore](#backup-and-restore)            |
| `ARTIFACTORY_BACKUP_PASSPHRASE`            | scheduled backups not encrypted                | Passphrase of the scheduled backups, at least 12 characters                                |
| `ARTIFACTORY_UPSTREAM_PROXY`               | direct connections                             | `host:port` of an http proxy for remote repositories, see [Remote and virtual package repositories](#remote-and-virtual-package-repositories) |
| `ARTIFACTORY_DB_URL`                       | `jdbc:postgresql://localhost:5432/artifactory` | JDBC url                                                                                   |
| `ARTIFACTORY_DB_USERNAME`                  | required (`artifactory` in the image)          | Database user                                                                              |
| `ARTIFACTORY_DB_PASSWORD`                  | required                                       | Database password                                                                          |
| `ARTIFACTORY_DB_POOL_SIZE`                 | `10`                                           | HikariCP maximum pool size                                                                 |
| `ARTIFACTORY_LOG_ALL`                      | `WARN`                                         | Log level of third-party libraries (Jetty, HikariCP), the server itself always logs `INFO` |

Without `ARTIFACTORY_BASE_URL` the public url is derived from the request. The client controlled `X-Forwarded-Host`,
`X-Forwarded-Proto` and `X-Forwarded-Prefix` headers are only trusted when `ARTIFACTORY_TRUST_PROXY=true` (otherwise the
`Host` header and the request scheme are used). **Set `ARTIFACTORY_BASE_URL` in production**, or only enable
`ARTIFACTORY_TRUST_PROXY` behind a reverse proxy that sets these headers, so generated download urls can not be
redirected to an attacker host via a forged `Host`/`X-Forwarded-Host` header.
The client address used for the login lockout is the last `X-Forwarded-For` entry,
because the proxy appends the address it received the request from and all earlier entries can be forged by the client.
Without `ARTIFACTORY_TRUST_PROXY` every client behind a reverse proxy has the address of the proxy.
The login lockout then locks all users out after the failures of anyone, and token ip allowlists and the addresses in the audit log only show the proxy.
The server logs a warning once when a request carries `X-Forwarded-For` while the option is off, because the misconfiguration is otherwise silent.
The database schema is created on startup and later schema changes are applied as versioned migrations (recorded in `_sql_migrations`).
Files are stored content addressed (sha256) in storage locations, by default below `ARTIFACTORY_STORAGE_PATH`, see [Storage locations](#storage-locations).
A blob that no file references any more is deleted once it was not stored for one hour,
because an upload stores its blob before the file is committed to the database and a younger blob may still be in use.
The maintenance job removes such blobs in every storage location, temporary files older than a day, expired sessions,
audit log entries older than `ARTIFACTORY_AUDIT_RETENTION_DAYS`, the download statistics of deleted files, the stored signatures and signature results of deleted files,
the integrity results of deleted files and blobs and the vulnerability results of deleted versions.
It finds the orphaned blobs in the database without listing a location, the listing is left to the less frequent full sweep, see [Storage sweeps](#storage-sweeps).
The upstream password of remote repositories, the signing secret of webhooks and the secrets of sftp storage locations are needed in plain form to authenticate and to sign,
so they can not be hashed like passwords and tokens.
They are stored encrypted with AES-GCM under a key derived from the pepper, see [Passwords, two-factor authentication and recovery](#passwords-two-factor-authentication-and-recovery),
because the pepper is kept out of the database and a database dump alone then does not expose the credentials for other systems.
Credentials stored in plain text by an earlier version are encrypted on the next start.
A full backup carries the pepper and is therefore as sensitive as the server itself, see [Backup and restore](#backup-and-restore).
`GET /health` responds with `503` while the database is unreachable, so load balancers and orchestrators can detect it.
Without `ARTIFACTORY_ADMIN_PASSWORD` the password of the initial administrator is generated into `initial-admin-password` in `ARTIFACTORY_STORAGE_PATH`, readable only by the owner,
and not written to the log, because logs are often collected centrally and kept longer than the initial password stays unchanged.
Change the password after the first sign in and delete the file.
For production deployments, set a strong `ARTIFACTORY_ADMIN_PASSWORD` (user passwords created through the API must be at least 12 characters), a dedicated `ARTIFACTORY_DB_PASSWORD`, and leave `ARTIFACTORY_ENABLE_API_DOCS` disabled. Uploaded
artifacts are always served with `Content-Disposition: attachment` and `X-Content-Type-Options: nosniff` so they can not execute in the browser.

### Runtime settings
Environment variables configure what the server needs to start, runtime settings are feature toggles and parameters that administrators change while it runs.
They are stored in the database and changed on the settings page of the web ui or with `PATCH /api/settings`,
whose body is a json object of the new values by key, for example `{"downloads.statistics": false}`.
A change applies right away without a restart and is recorded in the audit log with the old and the new value.
`null` resets a setting to its default, and a value equal to the default is stored as the default,
so a setting that follows an environment variable keeps following it when the variable changes.
All values of a request are validated before any is written, a request with one invalid value changes nothing.

| Setting                     | Default                                    | Description                                                                        |
|-----------------------------|--------------------------------------------|------------------------------------------------------------------------------------|
| `downloads.statistics`      | `true`                                     | Count the downloads of every file, see [Download statistics](#download-statistics) |
| `jobs.maintenance.enabled`  | `true`                                     | Run the maintenance job                                                            |
| `jobs.maintenance.interval` | `ARTIFACTORY_MAINTENANCE_INTERVAL_MINUTES` | Minutes between the end of a maintenance run and the start of the next one         |
| `storage.migration.parallelism` | `2`                                        | Blobs a storage migration copies at the same time, see [Storage migrations](#storage-migrations) |
| `storage.migration.max-bytes-per-second` | `0`                                        | Bandwidth limit of all running storage migrations together, `0` for no limit       |
| `storage.temp.clear-min-age` | `60`                                       | Default and lowest minimum age in minutes of temporary files cleared by hand       |
| `storage.sftp.max-channels` | `8`                                        | Concurrent sftp channels of an sftp location, downloads use at most one less       |
| `storage.sweep.full-interval` | `168`                                    | Hours between the starts of two full sweeps of a location, `0` to only sweep by hand, see [Storage sweeps](#storage-sweeps) |
| `jobs.integrity.enabled`    | `false`                                    | Run the integrity check, see [Storage integrity](#storage-integrity)               |
| `integrity.time-budget`     | `30`                                       | Minutes one run of the integrity check reads blobs                                 |
| `integrity.max-rate`        | `67108864` (64 MiB)                        | Bytes per second the integrity check reads at most, `0` for no limit               |
| `integrity.reverify-days`   | `30`                                       | Days after which a verified blob is read again                                     |
| `jobs.vulnerabilities.enabled` | `false`                                 | Run the vulnerability scan, see [Vulnerabilities](#vulnerabilities)                |
| `vulnerabilities.osv-url`   | `https://api.osv.dev`                      | Base url of the OSV api                                                            |
| `vulnerabilities.requests-per-minute` | `600`                            | Requests per minute the scan sends to OSV at most                                  |
| `vulnerabilities.rescan-hours` | `24`                                    | Hours after which a scanned version is scanned again                               |
| `vulnerabilities.scan-new`  | `true`                                     | Scan a version as soon as it was published, cached or promoted                     |
| `jobs.backup.enabled`       | `false`                                    | Write scheduled backups, see [Scheduled backups](#scheduled-backups)               |
| `jobs.backup.interval`      | `1440`                                     | Minutes between the end of a scheduled backup and the start of the next one        |
| `backup.keep`               | `7`                                        | Number of scheduled backups that are kept                                          |
| `backup.repositories`       |                                            | Comma separated repositories (`type/name`) of a scheduled backup, empty for a full backup |
| `backup.include-audit`      | `true`                                     | Scheduled full backups carry the audit log                                         |
| `backup.include-statistics` | `true`                                     | Scheduled backups carry the download statistics                                    |
| `backup.include-cache`      | `false`                                    | Scheduled backups carry the cached content of remote repositories                  |
| `notifications.mail.delay`  | `5`                                        | Minutes events are collected for one mail, see [Mail notifications](#mail-notifications) |

Every repository has settings of its own, changed in the settings tab of the repository or with `PATCH /api/repositories/{type}/{name}/settings` in the same way.

| Setting             | Default  | Description                                                                                        |
|---------------------|----------|----------------------------------------------------------------------------------------------------|
| `storage.max-size`  | no limit | Storage quota in bytes, see [Storage quotas](#storage-quotas), `null` removes it                   |
| `signing.enabled`   | `false`  | Local Maven repositories only, serve signatures of the server key, see [Signatures](#signatures)   |
| `signatures.policy` | `off`    | `off`, `verify` or `require`, local Maven and PyPI and all OCI repositories, see [Signatures](#signatures) |
| `jobs.integrity.enabled` | `true` | Local and remote repositories, verify the stored files while the integrity check is enabled |
| `integrity.repair` | `true` | Remote repositories only, fetch a damaged cached file from the upstream again right away |
| `jobs.vulnerabilities.enabled` | `true` | Local and remote repositories of the scanned types, scan the versions while the vulnerability scan is enabled |
| `vulnerabilities.min-severity` | `all` | `all`, `low`, `medium`, `high` or `critical`, the lowest severity the repository shows and announces |

A setting that only applies to some repositories is neither listed nor accepted for the others, so the settings tab only offers what has an effect.

The settings of the [retention jobs](#retention-jobs) are repository settings as well, they are listed there.

### Scheduled jobs
Recurring work runs as jobs of a scheduler, each job has the settings `jobs.{name}.enabled` and `jobs.{name}.interval` in minutes.
The next run starts one interval after the previous run ended, so a slow run never overlaps the next one,
and a run that is due while the same job still runs is skipped.
The last run of every job is stored with its start, end, result, summary or error and what started it,
so the schedule continues after a restart instead of running every job on startup.
The first run after a start is due one interval after the stored last run, but at the earliest one minute after the start, so the jobs do not slow down the startup.
Each job lives on the page where its result is shown or its subject is configured, because that is where an administrator looks for it.
The scheduled backup is on `Backup > Automatic`, the integrity check on `Storage > Integrity`, the full storage sweep on `Storage`,
the vulnerability scan and the signature verification on `Settings > Security`, the maintenance on `Settings`
and the three [retention jobs](#retention-jobs) on `Settings > Repository cleanup`.
There a job shows a status line with its state, its next run and the result of its last run, and below it a card with the switch, the interval and "Run now",
because the switch of a job exists once, so it is always clear which one applies.
The card lists what matters for that job in its own terms, such as the next backup, the kept archives and whether they are encrypted,
the checked and the damaged files of the integrity check, the progress of the sweep per storage location
or the repositories a cleanup job is switched on for and whether they are in a dry run,
because a bare job summary does not tell an administrator whether to act.
The interval is entered as a number of minutes, hours or days, because an interval of a day typed as 1440 minutes is easy to get wrong.
Other pages that belong to a job, such as `Storage > Settings` and the settings tab of a repository, only show its status line with a link to its page,
so a failed run is visible where its effect is missed without a second set of controls.
The former page `#/settings/jobs` and its links `#/settings/jobs?job={name}` redirect to the page of the job, so old bookmarks keep working.
`GET /api/jobs` lists with every job per repository the repositories it is switched on for and whether it runs as a dry run in each of them,
because the cleanup page shows them without reading the settings of every repository.
`POST /api/jobs/{name}/run` (or "Run now") starts a run right away, even of a disabled job,
because an administrator may want to run a job by hand without scheduling it.
The description of a job is one or two sentences of what it does and what a user must know before enabling it,
because the same text is shown next to the switch of the job in the settings of a repository.
Two jobs run at the same time at most, because the jobs are housekeeping and should not compete with the requests for the database.
A job can also be configured per repository, its settings then appear in the settings tab of each repository while the job is enabled for the instance,
because a repository setting of a disabled job would have no effect.
The stored repository settings of a job are kept while it is disabled and apply again once it is enabled.
A job per repository can be limited to a scope of repository classes and types, and a single setting of it can be limited further,
because a setting that can never have an effect on a repository only clutters its settings tab.
The api neither lists nor accepts a setting outside the scope of a repository (`400 Bad Request`), so the web ui shows only the settings that apply.

### Retention jobs
Three jobs per repository delete content by rules configured per repository.
Each of them is disabled for every repository by default and has the setting `dry-run`, which defaults to `true`,
because deleting is destructive and an administrator should see what a rule would delete before it deletes anything.
A dry run only reports in the summary of the run what it would delete.
The summary of a run names the deleted items of each repository with their count and size, at most 10 names per repository,
because the stored summary is limited and the audit log lists every deletion anyway.
The jobs are enabled for the instance by default and run once a day, so their settings appear in the settings tab of the repositories they apply to without a further step.
Nothing is ever deleted in a virtual repository directly, because it stores nothing of its own, the jobs apply to its members instead.
Deletions go through the same paths as a deletion by hand, so the audit log, the webhooks, the storage quota and the generated metadata stay consistent.

| Setting | Default | Repositories | Description |
| --- | --- | --- | --- |
| `jobs.oci-untagged-cleanup.enabled` | `false` | local OCI | Delete untagged manifests |
| `jobs.oci-untagged-cleanup.dry-run` | `true` | local OCI | Only report what would be deleted |
| `jobs.oci-untagged-cleanup.min-age` | `7` | local OCI | Days (1 to 3650) since its push after which an untagged manifest is deleted |
| `jobs.remote-cache-expiry.enabled` | `false` | remote | Delete idle cached files |
| `jobs.remote-cache-expiry.dry-run` | `true` | remote | Only report what would be deleted |
| `jobs.remote-cache-expiry.max-idle` | `30` | remote | Days (0 to 36500) without a request served from the cache after which a cached file is deleted, `0` for no limit |
| `jobs.remote-cache-expiry.max-size` | `0` | remote | Bytes the cached files are kept below, least recently used first, `0` for no limit |
| `jobs.version-retention.enabled` | `false` | local except generic and OCI | Delete old versions |
| `jobs.version-retention.dry-run` | `true` | local except generic and OCI | Only report what would be deleted |
| `jobs.version-retention.keep-last` | `10` | local except generic and OCI | Most recently uploaded versions (0 to 10000) kept per package, `0` for no limit |
| `jobs.version-retention.max-age` | `0` | local except generic and OCI | Days (0 to 36500) since the upload after which a version is deleted, `0` for no limit |
| `jobs.version-retention.keep-patterns` | none | local except generic and OCI | Glob patterns of versions that are never deleted, separated by commas, e.g. `1.*, *-lts` |
| `jobs.version-retention.snapshot-builds` | `3` | local Maven | Timestamped builds (0 to 1000) kept per snapshot version, `0` keeps all |
| `jobs.version-retention.snapshot-max-age` | `30` | local Maven | Days (0 to 36500) without a new build after which a snapshot version is deleted, `0` for no limit |

`oci-untagged-cleanup` deletes the manifests of a local OCI repository that no tag points to once they are older than the minimum age,
because an untagged manifest is usually the leftover of a moved tag and keeps its layers alive.
The minimum age protects a push in progress, whose manifests can be pushed by digest before the tag or the index that lists them.
A push of a manifest that is stored already restarts its minimum age, the time of that push is kept in the metadata of the version as `pushedAt`
while the version keeps its creation time, so a client that pushes an existing child manifest again and its index right after never finds the child deleted in between.
A manifest is kept if any tag points to it, mutable tags included, if a kept index lists it, if it is a referrer (its `subject`) of a kept manifest,
or if it is the subject of a kept referrer, because each of these would otherwise leave a kept manifest pointing to nothing.
Nothing of an image is deleted while one of its manifests can not be read, because the unknown references of that manifest could point to any other manifest of the image.
The rules are applied until nothing changes, so a signature of a manifest of a tagged index is kept as well.
The manifests of a repository are read, selected and deleted while its reference lock is held, so a manifest push, an upload or a promotion into it waits for the cleanup,
so it can not tag a manifest that is just being deleted.
Right after deleting manifests the job runs the blob garbage collection of the repository, so the layers only the deleted manifests referenced are freed in the same run.
The collection deletes every unreferenced blob of the repository older than 24 hours, so the count of deleted blobs in the summary can include blobs that earlier deletions
or aborted pushes left over.
A layer younger than 24 hours is left to the garbage collection of a later maintenance run, the same age the maintenance job uses to protect the blobs of a push in progress.
A deleted manifest is recorded as `package.delete` in the audit log and fires the webhook `package.deleted`, like `DELETE /api/repositories/{type}/{name}/packages`.

`remote-cache-expiry` deletes the cached files of a remote repository that were not used for the maximum idle time,
because a cached file is a copy of the upstream that is fetched again on its next request.
Every request served from the cache is a use, also a `HEAD`, a revalidation answered with `304 Not Modified` and a file that is no download (the `.mod` and `.info` of a Go module),
because each of them shows that the cached copy is still needed.
These accesses are tracked apart from the download statistics in the table `cache_accesses`, because a `HEAD` or a `304` is no download and must not change the counts,
and they are tracked whether download statistics are turned on or not.
Like the downloads they are kept in memory and written every 10 seconds, the accesses still in memory are written before the files are selected, so a file used seconds ago is not idle.
The last use of a file is its last access or last download, whichever is later, or the time it was cached if that is later or the file was never used.
With a maximum cache size the least recently used of the remaining files are deleted until the cache fits into it.
A deleted file is recorded as `artifact.delete` in the audit log but fires no webhook,
because caching a file fires none either and the content of the upstream did not change.
A cached package version whose last file was deleted is removed together with the tags pointing to it, so the package lists only show what is cached.
Most metadata documents of a remote repository (packuments, version lists, indexes) are stored apart from the files and follow `ARTIFACTORY_REMOTE_METADATA_TTL_MINUTES`, the job does not touch them.
A few are cached as files, e.g. the `maven-metadata.xml` of a Maven remote repository, and can expire like any cached file.
Only the stale copy is lost that would be served while the upstream does not answer, because such a file is fetched again once its time to live passed anyway.
The `dists/` indexes of a Debian remote repository are never deleted by the job and do not count towards the maximum size,
because the repository drops them itself once the upstream published a new release, and without them pool files are streamed without caching.

`version-retention` deletes old versions of the packages of a local repository.
Generic repositories have no versions and the manifests of OCI repositories are handled by `oci-untagged-cleanup`, so the job does not apply to them.
The last versions are the most recently uploaded ones, because the upload order is the same for every format while not every format has a version order.
With `keep-last` and `max-age` both set a version is deleted only if it is neither among the last versions nor younger than the maximum age,
because the rule that keeps a version should win over the rule that deletes it.
With only one of them set that one decides, with none set nothing is deleted.
A version is never deleted if it is the newest of its package, by upload and by the version order of the format
(Maven, semver for npm, Cargo and NuGet, PEP 440, Go, and for Debian the order of `dpkg --compare-versions` with epoch, upstream version and revision),
if a tag points to it (an npm dist tag like `latest`), or if it matches a keep pattern.
Versions the order ranks equal to the highest one are all kept, because which of them is the newest is undefined.
A package whose versions the version order can not compare keeps all of them.
A keep pattern that is stored but no longer valid skips the repository with an error in the summary, the other repositories are cleaned as usual,
because ignoring the patterns would delete exactly the versions they should keep.
The versions of a Debian package are evaluated per distribution and component, the way the indexes group them,
and a version file is only deleted from the distributions where it falls out of retention.
A package therefore never disappears from a distribution because a newer version exists in another one, and the version itself is only deleted once none of its files is left.
The time a version was uploaded to a distribution is its first file there.
Maven snapshot versions follow their own rules instead of `keep-last` and `max-age`, because snapshots are rebuilt all the time and releases are not.
The timestamped builds of a snapshot version beyond the last `snapshot-builds` are deleted with all their files, and a snapshot version without a new build for `snapshot-max-age` is deleted as a whole.
The newest release and the newest snapshot version of a package are both kept, and a snapshot version always keeps its newest build.
Each package is checked and cleaned in one transaction.
Its versions are locked for update first and its tags are read afterwards, and setting a tag locks its version for share,
so a tag set before the lock is seen and a tag set after it waits until the deletion is committed and is then not set on the deleted version.
Before a version is deleted its files are read again, a version whose files changed since it was selected (an upload added a file) is skipped in this run and checked again in the next one.
Files are deleted by path and the version only once none of its files is left, so a file uploaded at the same time is never deleted with it.
Every upload locks the version of a file for update in the transaction that records the file, before the file is inserted, whatever the format.
Without this lock an upload that was not committed yet when the job read the files would leave its file without a version once the job deleted the last file it saw.
With it either the upload commits first and the job, which locks the versions before it reads the files, sees the new file,
or the upload waits until the deletion is committed, finds no version and records its file together with a new version.
The lock is exclusive and not for share, because an upload may update the version afterwards (its metadata), and two uploads holding a shared lock that both update the version would deadlock.
Concurrent uploads of files of the same version are therefore serialized at the version row, which costs little because the content is stored before the transaction starts.
The same lock protects `remote-cache-expiry`, which locks a cached version before it checks whether files of it are left.
The uploads and deletes of a Debian repository additionally wait for the cleanup of a package, because they are serialized by the same repository lock.
A deleted version is recorded as `package.delete` and its files as `artifact.delete` in the audit log and fires the matching webhooks.
Maven metadata, npm packuments, the PyPI simple index, NuGet registrations, Cargo index lines, Debian indexes and Go version lists are generated from the stored versions,
so they no longer list a deleted version right after the commit.

### Storage locations
The content of the blobs is stored in storage locations, the database records which location holds which blob (table `blobs`).
An existing installation gets the location `default` on the upgrade, a local location without a path that follows `ARTIFACTORY_STORAGE_PATH`,
and the upgrade records every blob referenced by a file in it, so no file has to move and the layout `blobs/ab/cd/<sha256>` stays the same.
The `default` location keeps following `ARTIFACTORY_STORAGE_PATH` as long as no path was set for it,
because then a changed variable keeps working as before, and once an administrator sets a path the location keeps that path.
It can be renamed, changed and deleted like any other location once it holds no blobs and is not the write target.
Exactly one active location is the write target, new blobs are written to it while existing blobs are read from the location that holds them.
A location is `active`, `read_only` (blobs are read, it can not be the write target or the target of a migration) or `draining` (the source of a running migration).
Two locations must never store to the same place, because the full sweep of one would delete the blobs of the other as stray copies, so such a location is rejected.
The path, host, user and base directory of a location that holds blobs can not change (`409`), because its blobs would stay behind,
a new location is created and the blobs are migrated to it instead.
A location that is the target of a migration stays `active` until the migration ended, because the migration writes to it.
Locations are managed on the storage page of the web ui or through `/api/storage/locations`, all changes are recorded in the audit log.
A test (`POST /api/storage/locations/{id}/test`) writes, reads back and deletes a probe file, its result is shown as the health of the location until the next test.
Every location is tested once in the background after the start, because the results are kept in memory and the marker of a remote location is only checked by a test,
so a remote location would otherwise not be accepted as write target or migration target after a restart until an administrator tested it by hand.
The list of locations shows the number and size of their blobs and, where the location can tell, the free and total space.

Every location has a random marker id, stored with the location and written to the file `.lartifactory-location` in its root when it is created or first used.
Comparing paths alone can not detect two locations that reach the same place, such as a bind mount, a Storage Box reached through its main and a sub account,
two spellings of a base directory or a host alias next to its address, but the marker of the other location in the root can.
The marker is checked before a location is read or written and again before every deletion, that is the orphan sweep, every prefix of the full sweep,
the delayed deletion of migrated source copies and the deletion of the location.
A check is reused for reads and writes for 5 seconds on a local location and for a minute on a remote one, because reading the marker before every read would double the requests.
A local location reads its marker file once more right before every write and every rename of a written blob, also when the cached check is younger,
because a share unmounted right after a check would otherwise receive the writes of up to 5 seconds on its mount point, and reading a small local file costs far less than the write it guards.
The check before a write only reads the marker and never writes it, so a missing marker always makes the write fail with `503`.
An sftp location does not read its marker before every write and relies on the cached check,
because a remote directory does not disappear the way a share is unmounted, where the empty mount point silently takes the writes on the local disk.
A base directory that was removed or renamed on the server makes a write fail instead, since directories that are known to exist are not created again,
and a check per write would cost a round trip per blob over the internet for a case that ends in a failed write anyway.
A location whose root holds the marker of another location is never activated, made the write target or the target of a migration,
nothing is read, written or deleted there and the location shows `markerState: foreign`.
A location that holds blobs while its root has no marker answers `503` for its blobs and is not swept (`markerState: missing`),
because an empty directory is the mount point of a share that is not mounted, and writing below it would fill the local disk with blobs the share never sees.
A missing marker is written if the location holds no blobs or its root has the `blobs` directory,
so the `default` location of an existing installation gets its marker on the first start without any action.
The maintenance job names a skipped location with the reason in the summary of its run, and the test of a location fails with it.
Use a subdirectory of a mount as the path of a `local` location, not the mount point itself,
because the subdirectory does not exist while the share is not mounted, so the location is unavailable at once instead of looking empty.

Two types of locations exist:

- `local`: an absolute directory on the host or in the container.
  It also covers network shares the operator mounts, such as CIFS/SMB, sshfs or WebDAV through davfs2 or rclone, so these need no protocol code in the server.
  A missing directory is reported as unavailable and never created, because it would otherwise be created on the mount point of an unmounted share.
- `sftp`: native SFTP over ssh, the secure way to reach a Hetzner Storage Box over the internet.
  The configuration holds host, port (default `22`, `23` for the sftp access of a Storage Box), username, a base directory relative to the directory the user starts in,
  a private key in the OpenSSH format (ed25519 recommended) and optionally its passphrase.
  The key is given as a file path on the server, the recommended way with a secret mounted read only, or inline,
  then it is stored in the database encrypted with the pepper like the upstream passwords, because it is needed in plain form to log in.
  Password authentication works as well but is discouraged, because a password can be guessed and is sent to the server, while a key never leaves the server.
  Secrets are write only, the api only returns whether they are configured, and an omitted or empty secret keeps the stored one on a change.

The host key of an sftp location is pinned, the configuration holds its SHA256 fingerprint and a server that presents another key is rejected.
`POST /api/storage/locations/host-key` connects without logging in and returns the fingerprint of a server,
the web ui shows it for confirmation before it is stored, because trusting the first key silently would let a man in the middle in on the first connection.
Compare it with the fingerprint the provider documents.
One ssh session per location is opened on first use and reused for at most `storage.sftp.max-channels` concurrent sftp channels (default 8),
because OpenSSH allows 10 channels per connection by default and the providers limit the connections per account.
Downloads use at most one channel less, because a download holds its channel while the client reads, and many slow downloads would otherwise block uploads and migrations.
A channel that broke is closed alone and the operation is retried once on another channel,
the session is only replaced once it is closed itself, because replacing it would abort every other transfer on it.
A blob is uploaded under a temporary name in its target directory and renamed afterwards, so a half written blob is never visible.
Readers that need random access to a blob, such as the reading of a jar, a wheel or a Go module zip, get a local copy downloaded into the temporary directory for a remote location.
The startup never fails because a remote location is unreachable, only the requests that need its content answer `503`.

For a Hetzner Storage Box, create a sub account with its own base directory in the Hetzner console,
because a sub account is restricted to its directory and a leaked key then only exposes the blobs and not the backups of the box.
Enable SSH support for it, add the public key to `.ssh/authorized_keys` of the sub account and use port `23`.

FTP, FTPS, WebDAV and SMB are not implemented natively.
Plain FTP sends the credentials and the content unencrypted, SMB is not meant to be exposed to the internet,
and WebDAV has no reliable atomic rename and modification time, which the content addressed storage relies on.
These are mounted by the operator and used as a `local` location instead.
Borg, restic and rclone are backup tools that store snapshots and are no storage backends, back up the storage locations with them instead.

### Storage migrations
A storage migration (`POST /api/storage/migrations` with `source`, `target` and `verify`) moves all blobs of one location to another one in the background.
It runs on a thread of its own and is no scheduled job, because a migration of many blobs may take hours and must not block the two job slots of the maintenance.
While it runs, the source is `draining`, its blobs are still read but no new blob is written to it.
A source that is the write target hands that over to the target when the migration starts, because new blobs must not be written to a draining location.
The target must be `active` and hold its marker when the migration starts or resumes,
and only one migration at a time may use a location, because two migrations of the same blobs would compete for them.
Every blob is copied to a temporary name in the target and read back and compared with its digest if `verify` is set (the default),
without holding the lock of the blob, because a copy over the internet may take minutes and uploads of the same content would wait for it.
Under the lock the blob is checked to be still recorded in the source, then the copy is renamed to its final name and the blob is recorded in the target,
otherwise the copy is discarded.
The source copy is always deleted after the orphan grace period of one hour instead of right away (table `blob_deletions`),
because a reader may have opened it just before the blob moved.
Keeping source copies is no option, because a copy outside the location that records the blob is a stray copy the full sweep removes,
so a kept copy would silently disappear later, backups of a location are made with external tools such as restic or borg instead.
A due source copy is only deleted if the target still holds the content, otherwise the blob is recorded in the source again, because the source copy may be the last one.
The progress is stored after every batch of 100 blobs, so a migration that was running when the server stopped continues after the start.
`storage.migration.parallelism` blobs are copied at the same time and `storage.migration.max-bytes-per-second` limits the bandwidth, which applies to running migrations right away.
A migration can be paused, resumed and cancelled (`POST /api/storage/migrations/{id}/pause`, `/resume`, `/cancel`), the blobs moved so far stay in the target.
A blob recorded in the source after the migration passed its digest is moved by a further pass,
and a blob that fails is retried once at the end.
The migration then ends as `completed` once the source holds no blob any more, or as `failed` with the digests left in the source,
and the source gets its state from before the migration back.

### Storage sweeps
Two sweeps keep the locations and the database consistent, a cheap one in every maintenance run and a full one that lists the locations.
The split exists because listing every blob of a large sftp location on every maintenance run costs a directory listing per prefix directory over the internet,
while most of what a sweep finds, the blobs no file references any more, is known to the database.

The orphan sweep of the maintenance job deletes the blobs whose row in `blobs` no file references and that were not stored within the orphan grace period of one hour.
It finds them with one query per location and page of 500 blobs and does not list anything, so it stays cheap however many blobs a location holds.
Every blob is checked again under its lock before it is deleted, because a file referencing it may have been committed since the query.

The full sweep is the job `storage-sweep` and finds what only a listing shows:
content without a row in `blobs` (deleted if no file references it, its row is restored otherwise), stray copies of blobs recorded in another location
(deleted once the recorded location holds the content, otherwise the copy becomes the recorded one), blobs recorded in a location that it does not hold, and leftover temporary files of uploads.
It lists a location one prefix directory `blobs/ab` at a time and stores its progress in the table `storage_sweeps` after every prefix,
because a pass over a large remote location may take longer than one run, and a restart then continues with the next prefix instead of starting over.
A new pass of a location starts once `storage.sweep.full-interval` hours (default a week) passed since the start of its last pass, `0` never starts one automatically,
because stray copies and leftovers are rare and a weekly listing is enough to catch them while keeping the traffic to a remote location low.
The job runs every hour and continues the passes in progress for at most 10 minutes per run, at least one prefix per location, so a run never blocks one of the two job slots for long.
`POST /api/storage/locations/{id}/sweep` (or "Run full sweep now" on the storage page) requests a pass of a location and starts the job right away, a pass in progress simply continues.
A blob missing from its location is only counted after it was looked up once more, because a blob stored or moved into the location while it was listed is not part of the listing.
The storage page shows the progress and the counts of the pass in progress or of the last pass for every location, the summary of the job names them as well.
A location that can not be reached or does not hold its own marker keeps its progress and is named in the summary of the run instead of failing it, in both sweeps.

A temporary file of an upload (`.<sha256>.<random>.part` next to the final name of its blob) is left behind when the server crashes during a store or a migration.
The full sweep deletes such a file once it was not modified for 24 hours, the same age as a temporary file of the local temporary directory,
because no upload or copy of a single blob takes that long, while a younger file may belong to an upload in progress.
A file of a store in progress is never deleted, because the deletion takes the lock of its blob like the store,
and the files of the migrations running in this process are tracked and skipped whatever their age, because a copy at a low bandwidth limit may take longer than a day.
The count of deleted temporary files is part of the counts of the sweep.

### Temporary files
Temporary files are always local, in `ARTIFACTORY_TEMP_PATH`, which defaults to `tmp` below `ARTIFACTORY_STORAGE_PATH`, because uploads are hashed into them before they are stored.
The multipart uploads of the web ui and the downloads of blobs of remote locations use the same directory.
The maintenance job deletes files older than a day.
`GET /api/storage/temp` shows the number, size and oldest file, and `POST /api/storage/temp/clear?minAgeMinutes=` deletes older files by hand.
The minimum age defaults to `storage.temp.clear-min-age` and can not be lower, because younger files may belong to uploads in progress,
and the files of open OCI upload sessions are always kept.
It can be at most a year, a larger value is answered with `400`.
## Web UI
The server ships a web ui at `/ui/` (`/` redirects there). It shows an overview of the stored artifacts per repository type,
lets you browse packages, versions and files with their download counts, and covers the configuration of repositories, users, groups, permissions and tokens,
including copy-ready client setup snippets for every repository.
Administrators also get the audit log, the [runtime settings](#runtime-settings), the scheduled jobs on the pages of their features, the damaged files of the [integrity check](#storage-integrity), the [backups](#backup-and-restore) and can manage webhooks.
Every reader sees the known [vulnerabilities](#vulnerabilities) of the versions it can read.
Users with the `WRITE` level upload artifacts of every type without a client tool, see [Uploads of the web ui](#uploads-of-the-web-ui),
promote versions between repositories, see [Promotion](#promotion), and read the README and LICENSE of a version on its page, see [README and LICENSE](#readme-and-license).
Users sign in with their password or an access token, and without signing in the ui can be browsed as a guest, which shows the public repositories only.
Signing in creates a session (`POST /api/session`), which the server sets as an `HttpOnly` cookie, so no script of the page can read it, never the password or the access token.
With "keep me signed in" the cookie lasts as long as the session, otherwise it ends with the browser, and signing out revokes the session on the server and removes the cookie.
The cookie is `SameSite=Strict` and only authenticates a request that also carries `X-Requested-With: XMLHttpRequest`,
because another site can not send that header without a cors preflight, which the server never allows, so a forged request of another site stays anonymous.
Other clients get the session token in the response and send it as `Authorization: Bearer`, they never receive the cookie.
A session created with an access token has the level of the token, ends when the token expires or is revoked and never grants administration,
because the token it was exchanged for does not grant it either.
Counts, sizes, the package list, the search and the folders of the file browser are computed and paged by the server,
so the ui never loads all packages and files of an instance.
Downloads use a single use ticket (`POST /api/downloads`) that authenticates one request of one path within a minute,
because a plain link carries no authorization header and the browser can then stream the file to disk instead of buffering it in memory.
The ui is a React single page application in `ui/`, built with Vite and packaged into the jar by Gradle (requires Node.js 20.19+):

```bash
./gradlew buildUi           # build the ui into ui/dist (also part of processResources)
./gradlew shadowJar -PskipUi # package an already built ui/dist without running npm
cd ui && npm run dev        # development server on http://localhost:5173/ui/ proxying the api to localhost:8080
```

## Repositories
Repositories are created with the management api, every repository has one of the types below and is served at `/{type}/{repository}/`.

| Type      | Client url                                                        | Notes                                                                |
|-----------|-------------------------------------------------------------------|----------------------------------------------------------------------|
| `maven`   | `{base}/maven/{repo}`                                             | Maven 2 layout, `maven-metadata.xml` and checksums are generated     |
| `generic` | `{base}/generic/{repo}/{path}`                                    | Arbitrary files with `PUT`/`GET`/`HEAD`/`DELETE`, directory listings |
| `pypi`    | `{base}/pypi/{repo}/simple/` (pip), `{base}/pypi/{repo}/` (twine) | PEP 503 / PEP 691 simple api and the legacy upload api               |
| `npm`     | `{base}/npm/{repo}/`                                              | publish, dist-tags, deprecate, unpublish, search, legacy login       |
| `nuget`   | `{base}/nuget/{repo}/v3/index.json`                               | V3 feed: flat container, registrations, search, push, unlist/relist  |
| `cargo`   | `sparse+{base}/cargo/{repo}/index/`                               | Sparse index: publish, download, yank/unyank, search, owners         |
| `go`      | `GOPROXY={base}/go/{repo}`                                        | Module proxy protocol: upload, list, info, mod, zip, latest, delete  |
| `oci`     | `{host}/{repo}/{image}` (docker), `{base}/v2/`                    | OCI distribution api: push, pull, tags, referrers, catalog, delete   |
| `debian`  | `deb {base}/debian/{repo} {distribution} {component}`             | Signed APT repository: upload, `Packages`, `InRelease`, by-hash      |

Released versions are immutable: uploading a different file over an existing release returns `409 Conflict`
(Maven snapshots can always be redeployed, repositories can allow redeploys with `allowRedeploy`).
`npm`, `cargo` and `go` repositories reject `allowRedeploy`, because these ecosystems forbid overwriting a published version and their clients cache versions forever.
Go additionally records the checksum of every version in `go.sum` and in the public checksum database, a changed version fails every build that resolved it before.
Checksum sidecars (`file.sha1`) are a Maven feature, a `generic` repository stores a file named `file.sha256` like any other file.

### Names of repositories

The name of a repository only has to be unique among the repositories of its type, because the type is part of every url.
A Maven and a Cargo repository can both be named `libraries` and are served at `/maven/libraries/` and `/cargo/libraries/`.
Every repository has an `id`, a UUID that everything belonging to it is stored under, so the two share no files, grants or settings.

The management api refers to a repository as `type/name`, for example `maven/libraries`,
both in its paths (`/api/repositories/maven/libraries`) and in fields and filters such as `repository`.
A request can leave out the type in a field or a filter while only one repository has the name.
A name that several repositories have is refused with `400` where one of them has to be chosen, because guessing could grant access to the wrong one.
Members of a virtual repository and the target of a promotion always have the type of their repository, so their name is enough.

### Local, remote and virtual repositories

Besides normal local repositories, which store the artifacts that are published to them, a repository can be remote or virtual.
A remote repository proxies an upstream and optionally caches what is fetched.
A virtual repository aggregates several repositories and resolves reads across them in order.
Remote and virtual repositories are read-only and every type can be one, the protocol specific behaviour is described in the sections below.
Publishing to them answers `405 Method Not Allowed`, because the request is valid but the repository does not support the method.
A virtual repository has no deploy target either, because a publish that silently lands in one member is easy to misread as a publish to all of them,
and every client can publish to the local repository directly.
Signing in with `npm login` works on remote and virtual npm registries, because it only creates a token.
The class of a repository is fixed when it is created, a virtual repository stays virtual even when its last member is deleted.

```bash
# A remote repository proxying Maven Central, caching downloads locally
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d '{"name":"maven-central","type":"maven","remote":{"url":"https://repo1.maven.org/maven2","cacheEnabled":true}}'

# A virtual repository that serves releases, snapshots and the proxy under one url (first match wins)
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d '{"name":"maven-all","type":"maven","members":["releases","snapshots","maven-central"]}'
```

A remote repository fetches a missing artifact from `{upstream}/{path}`.
With `cacheEnabled` the fetched artifact is stored locally on first access.
Released artifacts are immutable and stay cached, while `maven-metadata.xml`, its checksums and snapshots change upstream,
so they are fetched again once the cached copy is older than `ARTIFACTORY_REMOTE_METADATA_TTL_MINUTES`.
If the upstream does not answer, the stale copy is served, because an outdated version list is more useful than a failed build.
Upstream files are streamed to storage instead of buffered, a file larger than the max upload size is rejected by its `Content-Length` before the download.
A virtual repository resolves each read against its members, local or remote, in order and serves the first match,
including the generated metadata, checksums and non-unique snapshot names of local members.
`maven-metadata.xml` is the exception, it is merged across all members so the version list contains the versions of every member.
Snapshot level metadata can not be merged, because build numbers are local to a repository, so the most recently updated one is served.
A virtual repository only resolves members the caller can read.
A public virtual repository with a private member therefore serves that member to its readers only,
because otherwise one toggle on the virtual repository would publish the private repository to everyone.
A cached file of a remote repository can be deleted with `DELETE` and the `DELETE` level, for example to drop a wrong artifact.
It is fetched from the upstream again on the next request.
The upstream settings and the members can be changed in the settings tab of the repository or with `PATCH /api/repositories/{type}/{name}`,
omitted fields of `remote` keep their stored value and an empty `username` removes the upstream credentials.
An empty `password` removes only the stored password and keeps the user, the web ui sends no password at all to keep it,
because a password is never returned and the field therefore starts empty.

### Remote and virtual package repositories
The package formats are proxied with their own protocol, the upstream url is the url a client of the format would use:

| Type     | Upstream url                                                   | Proxied                                                                     |
|----------|----------------------------------------------------------------|-----------------------------------------------------------------------------|
| `npm`    | `https://registry.npmjs.org`                                   | packuments (full and abbreviated), versions, dist-tags, tarballs, search    |
| `pypi`   | `https://pypi.org/simple`, a url without path gets `/simple`   | project pages (PEP 503 html and PEP 691 json), files                        |
| `nuget`  | `https://api.nuget.org/v3/index.json`                          | service index, flat container, nuspecs, registrations, search, autocomplete |
| `cargo`  | `https://index.crates.io` or `sparse+https://index.crates.io/` | `config.json`, sparse index files, crate downloads, search                  |
| `go`     | `https://proxy.golang.org`                                     | version lists, `@latest`, `.info`, `.mod`, `.zip`, checksum database        |
| `oci`    | `https://registry-1.docker.io`, `https://ghcr.io`              | manifests and indexes, blobs, tag lists, referrers                          |
| `debian` | `http://deb.debian.org/debian`                                 | `Release`, `InRelease`, `Packages` and the other indexes, pool files        |

OCI and Debian repositories are described in [Remote and virtual OCI repositories](#remote-and-virtual-oci-repositories) and [Remote and virtual Debian repositories](#remote-and-virtual-debian-repositories),
the rest of this section applies to the other package formats, Go repositories additionally follow [Remote and virtual Go repositories](#remote-and-virtual-go-repositories).

```bash
# A virtual npm registry that serves the internal packages first and everything else from the public registry
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d '{"name":"npmjs","type":"npm","remote":{"url":"https://registry.npmjs.org","cacheEnabled":true}}'
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d '{"name":"npm-all","type":"npm","members":["npm-local","npmjs"]}'
```

Metadata documents, such as packuments, project pages, registrations and index files, are fetched from the upstream and stored in the database.
A stored document is used until it is older than `ARTIFACTORY_REMOTE_METADATA_TTL_MINUTES`, then it is revalidated with its `ETag` (or `Last-Modified`),
and the stale copy is used while the upstream does not answer, for the same reason as for Maven metadata.
The documents are stored whether the repository caches artifacts or not, because every download of a package format is resolved from them.
They are kept in a table of their own instead of as files of the repository, because they are rewritten for every request,
would show up in the file lists and would count towards the storage quota, which limits the cached artifacts.
Changing the upstream url drops the stored documents, because the documents of another upstream link other artifacts.
Artifacts (tarballs, wheels and source distributions, `.nupkg` files, crates and Go module zips) never change once published,
so with `cacheEnabled` an artifact is stored on its first download and served without asking the upstream again, otherwise it is streamed on every request.
A cached artifact is recorded as a version of its package, so cached packages show up in the package lists, the search and the statistics like published ones.
It can be deleted with `DELETE /api/repositories/{type}/{name}/packages` or in the web ui with the `DELETE` level, and it is fetched again on the next request.
The protocol commands that change a package, such as `npm unpublish`, NuGet unlisting or `cargo yank`, answer `405`,
because they would change the package for every consumer of the upstream while only a cached copy can be dropped here.

The links of the documents are rewritten to the repository the client asked, so a client never talks to the upstream itself and needs no access to it.
A download is only fetched from a url the metadata links for that package and version: the tarball url of an npm packument, the link of a PyPI file,
the flat container of a NuGet feed for a version it lists, and the `dl` template of a Cargo registry for a version of the index.
A client can therefore not make the server fetch an arbitrary url.
The links may point to another host, pypi.org links files on `files.pythonhosted.org` and crates.io downloads from `static.crates.io`,
so links and redirects to other hosts are followed,
but a host other than the upstream host may only resolve to an internal address (loopback, private, link local such as a cloud metadata service, unique local, carrier grade NAT or a reserved range) if the upstream host does as well.
An IPv6 address that embeds an IPv4 address (NAT64 `64:ff9b::/96`, 6to4 `2002::/16`, IPv4-mapped and IPv4-compatible) counts as the embedded address,
because a NAT64 gateway or a 6to4 relay would otherwise forward `64:ff9b::a9fe:a9fe` to the cloud metadata service `169.254.169.254`.
An upstream inside the network is trusted to link other internal hosts, a public upstream is not, which prevents server side request forgery through a public index.
The connection to a host that passed the check for a public upstream uses the addresses of the check for a minute,
because a host could otherwise answer the check with a public address and the connection with an internal one (DNS rebinding).
Only such public addresses are pinned, a refused check pins nothing, so a parallel request can never connect to an address another check refused.
The JVM therefore caches no DNS answers, a cached answer would take the place of the pinned addresses.
Redirects from https to http are not followed.
Remote repositories ignore the proxy settings of the JVM (`https.proxyHost`), because a proxy resolves the host itself and the pinned addresses would not be used.
Where the internet is only reachable through a proxy, set `ARTIFACTORY_UPSTREAM_PROXY` to its `host:port`,
the proxy then has to refuse internal addresses itself, and the server logs a warning on startup as a reminder.
The upstream credentials are only sent to the scheme, host and port of the upstream url, because a file host or a redirect target must not learn them.
An artifact has to match the checksum its metadata declares (the `integrity` or `shasum` of npm, the hash of a PyPI link, the `cksum` of a Cargo index line),
otherwise it is rejected with `502 Bad Gateway` and not cached, because a changed artifact behind an unchanged checksum is either corrupt or tampered with.
A package of a NuGet feed has to match the `packageHash` of its catalog entry, which is read from the registration or the catalog leaf it links, a feed without it is taken as it is.
A package whose registration links a catalog leaf that can not be read is answered with `502 Bad Gateway` and not cached, because it would otherwise be cached unchecked and served from then on.
A cached artifact is sent to the client while it is stored, so a large file does not wait for the whole download, and the last chunk is held back until the checksum matched.
On a mismatch the connection is aborted, because an upstream without `Content-Length` would otherwise end in a complete looking `200` without its last chunk.
A Go module proxy declares no checksum, the go command verifies every module against `go.sum` and the checksum database itself.
A private module listed in `GONOSUMDB` or `GOPRIVATE` is therefore verified by nothing on its first download, a remote Go repository caches what its upstream sent,
so such a module should come from an upstream that is trusted like the server itself.
Registrations that a NuGet upstream sends gzip encoded, as nuget.org always does, are decoded.

A remote PyPI repository lists only the projects it cached in its project list, because the project list of pypi.org has hundreds of thousands of entries and pip never reads it.
The links of remote and virtual PyPI repositories name the project (`packages/{project}/{file}`), which selects the project page a file is resolved from.
The core metadata files of PEP 658 are not proxied, pip then downloads the distribution to read its metadata.
The JSON api (`/pypi/{project}/json`) is only served by local repositories.
Searches of remote repositories are passed to the upstream (the npm search, the NuGet search and autocomplete, the Cargo api of `config.json`) and are not cached,
because each query is different.
A search answers `502` if the upstream does not answer it.

A virtual repository merges the metadata of the members that allow the caller to read the package, in their order:

- npm: the versions are the union of all members and the first member that has a version wins, so the manifest, the tarball and the checksums of a version come from one member.
  A dist tag is taken from the first member that has it, so a local registry listed first decides what `latest` means,
  instead of a newer version of the same name in a later member, which may be an unrelated public package.
  The description and the readme are taken from the first member.
  An install with the abbreviated packument gets the abbreviated form of the merged packument.
- PyPI: the files of all members per project, a file name found in several members is taken from the first.
- NuGet: the versions of the flat container are the union of all members, and the registration items of all members,
  including pages an upstream only references, are merged into one inlined page where the first member wins per version.
- Cargo: the index lines of all members, the first member wins per version, versions that only differ in their build metadata are one version as for Cargo.
- Go: the version list is the union of all members, the `.info`, `.mod` and `.zip` of a version come from the first member that has it,
  and `@latest` is the latest of the versions the members select by the rules of the go command, the first member wins if several select the same version.
- Searches query every member and list a package found in several members once with the result of the first.

A download from a virtual repository is served by the first member that has the file, all download urls point to the virtual repository.
Listing an internal repository before a remote one does not prevent dependency confusion on its own:
a public package with the name of an internal one adds its versions to the merged list, and a range like `*` may pick them.
Internal packages therefore belong into a scope or a prefix that the public registry does not serve, or into a separate virtual repository.

### Remote and virtual OCI repositories
A remote OCI repository is a pull through cache of an upstream registry, such as Docker Hub, `ghcr.io` or a private registry.
Its upstream url is the url of the registry without `/v2/`, and the image names below the repository are the image names of the upstream,
so `docker pull repo.example.com/dockerhub/bitnami/nginx:latest` pulls `bitnami/nginx` from the remote repository `dockerhub`, as for a local repository.
Docker Hub serves its official images only below `library/`, which the docker cli adds by itself when it talks to Docker Hub.
A client that pulls through this server does not know that the upstream is Docker Hub, so for the hosts of Docker Hub a name without `/` gets `library/` added at the upstream,
and `repo.example.com/dockerhub/nginx` pulls `library/nginx`.
The image keeps the name the client pulled, so the cached image and the patterns of the grants use that name.
A path prefix in the upstream url is kept, so a local repository of another LArtifactory instance can be proxied with `{base}/oci/{repo}`.

```bash
# A pull through cache of Docker Hub
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d '{"name":"dockerhub","type":"oci","remote":{"url":"https://registry-1.docker.io","cacheEnabled":true}}'
docker pull repo.example.com/dockerhub/nginx:latest
```

Registries answer a request without a token with a `Bearer` challenge, which names a token realm, a service and a scope.
The token is fetched from the realm, anonymously or with the upstream credentials, and kept until 10 seconds before it expires,
so the pull of an image with many layers fetches one token instead of one per request.
Tokens are kept per image, upstream url and credentials, so a changed upstream configuration never uses a token of the old one.
The realm is usually another host than the registry (`auth.docker.io` for `registry-1.docker.io`), and the upstream credentials are sent to it,
because the registry names it as the place to authenticate and the docker cli does the same.
The realm still has to be allowed by the rules for other hosts of the [package repositories](#remote-and-virtual-package-repositories) and has to be an https url if the upstream is one,
so a registry can not make the server send the credentials to an internal address or over plain http.
A registry that answers with a `Basic` challenge gets the upstream credentials directly, and the token is never sent to a redirect to another host,
for example to the storage that Docker Hub redirects blob downloads to.

A tag is resolved to a digest at the upstream with a `HEAD` request, which Docker Hub does not count towards its pull limit.
The digest is stored as metadata document and used until it is older than `ARTIFACTORY_REMOTE_METADATA_TTL_MINUTES`,
and the stored digest is used while the upstream does not answer, for the same reason as the metadata of the other formats.
The `Accept` header of the client is passed to the upstream, because the digest of a tag of a multi-arch image depends on the manifest types the client accepts.
A stored digest of a type the client does not accept is resolved again with its `Accept` header, a client without one accepts every OCI and Docker manifest type.
A manifest is fetched by digest, checked against the digest and served with the media type of the upstream.
With `cacheEnabled` it is cached as version `sha256:{digest}` of the image and the resolved tags become its tags, so cached images show up in the web ui like pushed ones.
A digest never changes, so a cached manifest is served without asking the upstream again.
A blob is checked against its digest before it is cached and is stored at the same path as a pushed blob,
so all images of the repository share it and the blob store keeps one copy of identical content across all repositories.
A blob that does not match its digest is rejected with `502` and not cached, because the content is either corrupt or tampered with.
The first download of a blob is therefore only answered once the whole blob was fetched and checked,
which takes longer than streaming it for large layers, but a client never receives an unchecked blob from the cache.
Without `cacheEnabled` manifests and blobs are passed through, the client checks the digest of every blob it pulls.
`HEAD` requests for a blob that is not cached are answered by the upstream, so a client that checks whether a blob exists does not trigger its download.
A caller restricted to some images gets a cached blob only if a cached manifest of the named image references it, otherwise the blob is requested from the upstream for that image,
which answers only for a blob of that image, so the cache does not reveal the blobs of other images.

The tag list is passed to the upstream with the page size and the last tag of the client, and the link to the next page points to the repository.
While the upstream does not answer, the tags of the cached images are listed.
The catalog lists the cached images, because Docker Hub and most public registries do not serve one.
The referrers are passed to the upstream, an upstream without the referrers api answers `404`, and clients then use the tag schema of the referrers,
which is resolved like any other tag.
Pushes, tag changes and deletes answer `405` with the error code `UNSUPPORTED`, because they would have to change the upstream.
A cached image or version is deleted with `DELETE /api/repositories/{type}/{name}/packages` or in the web ui with the `DELETE` level and is fetched again on the next pull.
Blobs of a deleted manifest are removed by the maintenance job like the blobs of a local repository.

A virtual OCI repository resolves a manifest or a blob in the order of its members and serves the first match, local or remote.
Its tag list is the union of the tags of all members, the tags of a remote member are read from its upstream, and its catalog and referrers are the union of all members.
A member only serves the images its patterns allow the caller to read, as for the other formats.
A local repository listed first therefore decides which image a tag means, because the first member that knows the tag serves it.

### Remote and virtual Debian repositories
A remote Debian repository proxies an apt repository, its upstream url is the directory that contains `dists/` and `pool/`, for example `http://deb.debian.org/debian`.
The upstream signs its `Release` with its own key, so a proxied repository can either pass the indexes through unchanged, which makes clients trust the key of the upstream,
or verify them against the key of the upstream and sign them again with the key of this server.
A remote repository with `remote.upstreamKey`, the armored public key of the upstream, verifies and signs again, one without it passes the indexes through.
Verifying is the better default where the key is known, because clients then trust one key for every repository of this server,
the same sources line works for local, remote and virtual repositories, and the server rejects a tampered upstream before anything is cached.
Passing through still works without any setup, for example with the `debian-archive-keyring` that every Debian system has,
so a repository is usable before its administrator configured a key.
Only verifying would make every remote repository unusable until a key was configured, only passing through would make clients trust one key per upstream and leave the cache unverified.

```bash
# A remote repository of the Debian archive, verified with the key of the archive and signed again with the key of this server
gpg --export --armor --no-default-keyring --keyring /usr/share/keyrings/debian-archive-keyring.gpg > debian-archive.asc
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d "{\"name\":\"debian\",\"type\":\"debian\",\"remote\":{\"url\":\"http://deb.debian.org/debian\",\"cacheEnabled\":true,\"upstreamKey\":$(jq -Rs . debian-archive.asc)}}"
echo "deb [signed-by=/etc/apt/keyrings/lartifactory.asc] https://repo.example.com/debian/debian trixie main" | sudo tee /etc/apt/sources.list.d/debian-proxy.list
```

The `InRelease` of a distribution is verified as a cleartext signed document, an upstream without `InRelease` is verified with `Release` and `Release.gpg`.
The Debian archive signs with several keys at once, a document is valid if one of its signatures was made by a key of `upstreamKey` that is not revoked.
A fetched document that does not verify is not stored, so it never replaces the stored valid one, and is answered with `502` if no valid document is stored.
The stored document is verified again on every use, so a changed `upstreamKey` applies to the stored documents as well.
The text of the `Release` stays as the upstream signed it and only the signature is replaced, so the hashes it lists still match the files of the upstream and no index has to be generated.
The `Release`, `InRelease` and `Release.gpg` documents follow `ARTIFACTORY_REMOTE_METADATA_TTL_MINUTES` with the stale fallback of the other formats.
Every other file below `dists/` is only served if the `Release` lists it, and is checked against the size and the SHA-256 the `Release` declares before it is served,
also when the indexes are passed through, because apt would reject a mismatching index anyway.
A mismatch is answered with `502` and not cached.
The indexes are requested by path and by hash (`by-hash/SHA256/` and `by-hash/SHA512/`) and cached at `dists/{distribution}/{directory}/by-hash/SHA256/{hex}`,
where they never change, and they are fetched from the `by-hash` location of the upstream if its `Release` enables `Acquire-By-Hash`.
The cached indexes that neither the current nor the previous `Release` lists are deleted once the upstream published a new `Release`,
because the indexes of the previous one are still requested by a client that fetched the previous `InRelease`.
They are stored as files of the repository instead of metadata documents, because they are binary and can have tens of megabytes,
so they show up in the file list and count towards the storage quota, but they are indexes and are not counted as downloads.
Without `cacheEnabled` an index is still fetched into storage to check it before it is served, but not recorded, and the maintenance job removes it.

A file of the pool is checked against the SHA-256 and the size of the cached `Packages` index that lists it before it is cached,
and it is recorded as version of its package with the name, version and architecture of its control file, as an uploaded package.
A pool file that no cached index lists, for example after its index was deleted, is streamed without caching it, apt checks its hash against the index the client has.
Access patterns apply to the pool files by the package name in the file name, the indexes need read access to the whole repository as for a local repository.
Indexes compressed with `bz2`, `lzma` or `zstd` are served and checked like the others, but only `gz`, `xz` and uncompressed indexes are read to verify pool files,
because apt prefers `xz` and `gz` and the Debian archive publishes both.
Flat repositories without `dists/` are not supported.

A virtual Debian repository generates `Packages` and `Packages.gz` for each component and architecture from the indexes of its members,
the first member wins per package, version and architecture, and signs them with the key of this server like the indexes of a local repository.
The entries of a remote member are read from the verified or passed through indexes of its upstream,
a remote member without `upstreamKey` is therefore merged without verifying its upstream, only its hashes are checked.
A remote member whose `Release` does not verify is left out and the other members are still served, because one broken upstream should not break the whole repository.
The architectures are those of `ARTIFACTORY_DEBIAN_ARCHITECTURES` and of the local members, an architecture only a remote member lists is left out,
because a remote member can be a whole distribution of a mirror, and every architecture adds an index with all of its packages to the memory of the server.
The indexes are generated again once the indexes of a member changed, which is detected by the content of a local member and by the `Release` of a remote member,
which is revalidated after the metadata time to live.
They are kept in memory per set of merged members, and only the last 2 generations stay reachable by hash instead of 10,
because merged indexes of a mirror are much larger than the indexes of a local repository.
Merging a whole Debian distribution therefore needs several hundred megabytes of memory, a large mirror is better used through a remote repository directly,
and a virtual repository better combines internal repositories with small external ones.
Only members the caller can read as a whole are merged, a member the caller can only read in part is left out like the indexes of a local repository.
A file of the pool is served by the first member that has it and allows the caller to read its package.

### Remote and virtual Go repositories
A remote Go repository proxies an upstream module proxy, its upstream url is the url of `GOPROXY`, such as `https://proxy.golang.org` or `{base}/go/{repo}` of another instance.

```bash
# A remote repository of the public module proxy and a virtual repository that serves the internal modules first
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d '{"name":"go-proxy","type":"go","remote":{"url":"https://proxy.golang.org","cacheEnabled":true}}'
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d '{"name":"go-all","type":"go","members":["go-local","go-proxy"]}'
go env -w GOPROXY=https://repo.example.com/go/go-all
```

The version list and `@latest` of a module are metadata documents with the time to live and the stale fallback of the other formats, because both change with every release upstream.
The `.info`, `.mod` and `.zip` of a canonical version never change, so with `cacheEnabled` they are cached as files of the version on their first request and never fetched again.
The `.info` of a query, such as a branch name in `@v/main.info`, is a metadata document like the list, because the upstream resolves it to another version once the branch moved.
The module path is sent to the upstream escaped as the protocol requires, the cached files are stored unescaped like uploaded ones.

The go command asks the next proxy of `GOPROXY` only if a proxy answers `404` or `410`, any other error stops the resolution.
A remote repository therefore passes these two answers of its upstream on and answers `502` if the upstream does not answer and nothing is stored,
because an outage answered with `404` would make the go command fall back to the next proxy or to `direct` without notice,
which fetches the module from another source than the one configured and can send internal module paths to a public proxy.
A virtual repository skips a member that does not answer and answers `502` only if no member has the module and one of them did not answer,
so one broken member does not hide a module another member has.

A remote repository also proxies the checksum database of its upstream below `sumdb/{name}/`, as `proxy.golang.org` does for `sum.golang.org`.
Clients that can only reach this server then keep verifying public modules, instead of turning the verification off with `GOSUMDB=off`, which would remove the protection against a tampered upstream.
The answers are passed through without caching them, because the go command verifies the signed tree heads and tiles itself and keeps them in its own module cache.
The go command asks `sumdb/{name}/supported` first and connects to the checksum database directly if the proxy answers `404` or `410`,
which a local repository answers, because it has no upstream, and a remote repository answers if its upstream does not proxy the database.
A virtual repository proxies the database through its first remote member that the caller can read.

### Storage quotas
A repository can have a storage quota, the setting `storage.max-size` in bytes, which limits the total size of its files.
The size is the sum of the file sizes, as shown in the web ui, even where identical content is stored once,
because the deduplication is an implementation detail of the storage and a quota should not depend on what other repositories contain.
An upload that would exceed the quota is rejected with `507 Insufficient Storage` and nothing is stored.
`507` is used instead of `413 Payload Too Large`, because the request itself is acceptable and the same upload succeeds once space was freed or the quota was raised,
while `413` tells a client that this request is too large and already answers uploads beyond `ARTIFACTORY_MAX_UPLOAD_SIZE_MB`.
An upload with a `Content-Length` beyond the quota is rejected before its body is read,
and the real size is checked again in the transaction that records the file, because a declared size can be missing or wrong.
A redeploy only counts the difference to the file it replaces.
Concurrent uploads are checked independently, so several uploads that each fit can together exceed the quota by the size of the uploads in flight.
A row lock per repository would make this exact, but it would serialize all uploads to a repository, which matters more than a briefly exceeded quota.
The cached files of a remote repository count towards its quota.
A fetched file that does not fit any more is served from the upstream without caching it, instead of failing the request,
because the quota should limit the storage of the cache and not break builds that resolve through it.
Such a file is fetched again on every request until space was freed or the quota was raised.

### Signatures
The server signs Maven artifacts with a key of its own and verifies the signatures that uploaders attach to Maven artifacts,
PyPI distributions and OCI images against the public keys a repository trusts.

A local Maven repository with the setting `signing.enabled` serves a detached ASCII armored OpenPGP signature at `{file}.asc` for every artifact that was uploaded without one,
and its checksums at `{file}.asc.sha1` and so on, like the checksums of every other file.
A signature is made on its first request and stored with the digest of the artifact and the fingerprint of the key, and it is made again once the artifact or the key changed.
Signing on first use instead of at upload signs the versions that existed before the setting was turned on, promoted versions and the uploads of the web ui in the same way,
without a job that reads every artifact of a repository once and without signing artifacts nobody downloads.
The first request of a large artifact therefore reads it once, which a signature made at upload would only move to the upload.
A signature is dated at the creation of the file, so a signature that is made again, for example after a restore of the database, is identical to the first one.
An uploaded `.asc` is kept as it was uploaded and always wins over the signature of the server, because it was made by the publisher.

Maven artifacts are signed with a key of their own, `ARTIFACTORY_MAVEN_SIGNING_KEY` with `ARTIFACTORY_MAVEN_SIGNING_PASSPHRASE`,
which is generated into `maven-signing-key.asc` in `ARTIFACTORY_STORAGE_PATH` on first use like the Debian key.
Sharing the Debian key would tie both ecosystems to one key, a key that has to be replaced for Maven would then break every apt client until it imported the new key.
apt clients pin the Debian key with `signed-by` and Maven consumers pin the key of the artifacts in their own key lists, so the two keys are rotated independently.
A configured or previously generated key is loaded at startup, so a wrong passphrase stops the start.
The public key is served at `{base}/maven/{repo}/public.key` while the repository signs, and `GET /api/repositories/{type}/{name}/signing-key` returns it with its fingerprint,
its user ids and its creation time, which the setup tab of the repository shows for Maven and Debian repositories.

```bash
curl -u admin:password -X PATCH https://repo.example.com/api/repositories/maven/releases/settings -H 'Content-Type: application/json' -d '{"signing.enabled": true}'
curl -fsSL https://repo.example.com/maven/releases/public.key | gpg --import
curl -fsSLO https://repo.example.com/maven/releases/com/example/lib/1.0.0/lib-1.0.0.jar
curl -fsSLO https://repo.example.com/maven/releases/com/example/lib/1.0.0/lib-1.0.0.jar.asc
gpg --verify lib-1.0.0.jar.asc lib-1.0.0.jar
```

The setting `signatures.policy` decides what a repository does with uploaded signatures.
`off`, the default, verifies nothing, `verify` verifies the signatures against the trusted keys of the repository, shows the result and serves every file,
and `require` only serves files with a valid signature of a trusted key.
`off` is the default, because a repository without trusted keys could only report every file as unsigned or signed by an unknown key.
The policy applies to local Maven and PyPI repositories, whose signatures are uploaded files, and to every OCI repository,
because the signatures of an image are manifests that are found with the same resolution as a pull, which works for remote and virtual repositories as well.
The trusted keys are added with `POST /api/repositories/{type}/{name}/trusted-keys` and the body `{"key": "..."}`, listed with `GET` and removed with `DELETE .../trusted-keys/{fingerprint}`,
or in the settings tab of the repository, which shows the fingerprint, the user ids and the expiry of every key.
Maven and PyPI repositories trust armored OpenPGP public keys, OCI repositories PEM public keys of cosign and PEM certificates of Notation, and several keys can be pasted at once.
A text with a private key is rejected, so a secret key pasted by mistake is never stored.
Adding and removing a key is audited as `repository.key.add` and `repository.key.remove`.

```bash
gpg --export --armor release@example.com > release.asc
curl -u admin:password -X POST https://repo.example.com/api/repositories/maven/releases/trusted-keys -H 'Content-Type: application/json' -d "{\"key\":$(jq -Rs . release.asc)}"
curl -u admin:password -X PATCH https://repo.example.com/api/repositories/maven/releases/settings -H 'Content-Type: application/json' -d '{"signatures.policy": "require"}'
```

The result of a file is `valid` (a trusted key signed this content), `invalid` (the signature does not match the content, cannot be read, or the key was revoked or had expired when it signed),
`unknown-key` (a key the repository does not trust signed), `unsigned` or `unverified` (a signature of a format the server detects but does not verify).
A file with several signatures is valid if one of them is valid, because one trusted signature is enough and a second signature of another key is common.
A signature that was made before its key expired stays valid, because the signature time is part of the signed data.
The page of a version shows the status of every file with the fingerprint of the key and the signer, `GET /api/repositories/{type}/{name}/signatures?package=&version=` returns it.
A result is stored with the digest of the file, of its signatures and of the trusted keys of the repository, so a file is only verified again once one of them changed.
Adding or removing a key and changing the policy starts the job `signatures`, which verifies the outdated results of every repository with a policy, and it also runs once a day.
A result is verified again on first use as well, the job keeps the status of the version pages current and makes the first download after a change of the keys fast.

Maven uploads the signature after the artifact, so a repository that requires signatures cannot reject the artifact when it arrives.
It stores the artifact and answers it with `403` until its valid `.asc` arrived, and `maven-metadata.xml` only lists the versions whose artifacts all have a valid signature,
so a build never resolves a version it cannot download.
The uploaded `maven-metadata.xml` is the last request of a deploy and is rejected with `400` naming the artifacts without a valid signature,
so `mvn deploy` and `gradle publish` fail with the reason instead of leaving a version that is never served.
Holding back the response of the artifact until its signature arrived does not work, because the clients upload one file after another,
and a separate quarantine area would only move the same check to another place.
An upload of the web ui and a promotion bring every file of a version at once, they are checked before the first file is stored and rejected with `400`.
A signature made by the server key does not satisfy `require`, because it says that the server stored the file and not who published it,
unless an administrator adds the public key of the server to the trusted keys.

twine sends the signature of a PyPI distribution with the distribution in one request (`twine upload --sign`, the field `gpg_signature`),
so it is verified before the distribution is stored, and a repository that requires signatures rejects an unsigned or invalid upload with `400`.
A stored file without a valid signature is not served (`403`) and not listed while the repository requires signatures,
because files stored before the policy was set to `require` or signed by a key that was removed since were never checked against the current keys.
A promotion into such a repository needs a valid signature of every promoted file as well.
The signature is kept with the file and served at `{base}/pypi/{repo}/packages/{file}.asc`, where PyPI served it.
pip does not verify these signatures and pypi.org no longer accepts them, they are supported because they cost one field and protect internal indexes whose consumers verify them.

An OCI image is signed after it was pushed, so a repository that requires signatures refuses the pull of a manifest without a valid signature with `403` and the error code `DENIED`.
The signatures of a manifest are the manifest of the cosign tag `sha256-<hex>.sig`,
and the referrers of the manifest with the artifact type `application/vnd.dev.cosign.artifact.sig.v1+json` (cosign), `application/vnd.dev.sigstore.bundle.v0.3+json` (cosign 3) or `application/vnd.cncf.notary.signature` (Notation).
A cosign signature is a layer with the simple signing payload, the payload has to match the digest of its layer, its `critical.image.docker-manifest-digest` has to name the pulled manifest,
and the signature in the annotation `dev.cosignproject.cosign/signature` has to verify with a trusted ECDSA P-256, RSA or Ed25519 key.
A Sigstore bundle of cosign 3 is verified in the same way, its DSSE envelope signs an in-toto statement whose subject is the manifest.
A signature made for another manifest is invalid, so a signature copied from another image does not make an image signed.
Keyless signatures with a Fulcio certificate are reported as `unknown-key`, verifying them needs the trust root of Sigstore and the transparency log, which the server does not contact.
A Notation signature in a JWS envelope is verified against the trusted certificates, the certificate chain of the envelope has to lead to a trusted certificate,
every certificate that signs another one has to be a certificate authority with the key usage `keyCertSign`,
and the leaf has to have the key usage `digitalSignature` and the extended key usage `codeSigning`,
because a trusted authority that also issues TLS certificates would otherwise let the holder of any of them sign.
Every certificate of the chain has to be valid now, because the signing time is chosen by the signer and only a timestamp countersignature, which is not verified, would make it trustworthy.
The signature has to verify with the leaf key and the payload has to name the manifest.
JWS is verified because it only needs json, base64 and the signature algorithms of the JDK, a COSE envelope needs a CBOR parser and is shown as signed with Notation but not verified (`unverified`).
The trust policy of Notation (registry scopes, trusted identities, revocation) is not evaluated, a trusted certificate trusts every signature it anchors.

An index has to be signed itself, and a platform manifest is pulled if it is signed itself or a valid signed index of the same image lists it,
because cosign signs the digest the tag points to, which is the index of a multi-platform image, and docker pulls the platform manifest by digest after the index.
Signatures, attestations and SBOMs stay pullable, because the clients that verify an image pull them and they are not signed themselves.
Only the content of a manifest decides whether it is one: its artifact type or config media type is a signature, attestation or SBOM type,
or every layer is a signature, attestation or SBOM layer, and it has no filesystem layer.
Neither a `subject` nor the tag it is pulled by exempts a manifest, because an ordinary image may carry a `subject` and may be pushed to any tag, and a runtime would run it.
A caller that may push the image reads its unsigned manifests in a local repository, because cosign and Notation read the manifest they sign after it was pushed,
and the caller could push the same content again anyway, so deployments should pull with credentials of the `READ` level.
Blobs are served without a check, because a blob is useless without a manifest that references it and checking every layer request would verify the manifest again for each layer.
A remote repository finds the signatures at its upstream (the cosign tag and the referrers api) and verifies them with its own trusted keys,
so it asks the upstream for the referrers of a manifest each time the manifest is verified while its signatures may have changed.
A virtual repository applies its own policy and keys, and a member that requires signatures refuses its unsigned manifests also when they are pulled through the virtual repository,
because otherwise the virtual repository would be a way around the policy of the member.


### Storage integrity
The job `integrity` reads the stored blobs again and compares them with the sha256 and the size their files were recorded with.
It is disabled by default, because reading every blob of a large storage costs disk bandwidth that also serves the downloads.
Once it is enabled in the runtime settings, every local and remote repository has the repository setting `jobs.integrity.enabled`, which is on by default,
because an administrator who enables the check wants the whole storage verified and turns it off only for repositories that do not need it.
Virtual repositories have no setting, they store nothing and their members are verified themselves.

A run reads the blobs of the enabled repositories, the least recently verified first, and stores the time of the verification per blob.
It stops once its time budget `integrity.time-budget` is used up, and the next run continues with the blobs that were verified least recently.
The stored times make a cursor unnecessary, a run that was stopped by the budget, a restart or a failure continues where the last one left,
and a blob of a new upload is verified in the next run, because it was never verified.
A blob verified within `integrity.reverify-days` is skipped, so a storage of several terabytes is read once per interval in slices of the time budget instead of in one run that blocks a scheduler thread for days.
Reading is limited to `integrity.max-rate` bytes per second, averaged over the run, so a run does not saturate the disk.
A blob that is being read when the budget ends is read to its end, because stopping in the middle would leave a blob that is larger than one budget unverified forever.
A blob is read from the [storage location](#storage-locations) it is recorded in, and its size is counted while it is read, because a remote location can not tell it beforehand.
A blob in a location that can not be reached is reported as `unreadable`.

A damaged blob is a problem of every file that references it, because identical content is stored once.
The problems are `missing` (the blob does not exist), `unreadable` (the blob can not be read), `size` (the blob has another size than the record) and `digest` (the content has another sha256).
A new problem is recorded in the audit log as `integrity.problem` and fires the webhook event `integrity.problem` with the path as target and the kind, the expected and the actual size and digest as `details`.
A problem that a later run confirms is not announced again, and a problem disappears once the file is intact again, replaced or deleted.
Blobs that no file references are not verified, the maintenance job deletes them, see [Configuration](#configuration).

The page `Storage > Integrity` of the administration and the tab `Integrity` of a repository list the damaged files, `GET /api/integrity` and `GET /api/repositories/{type}/{name}/integrity` return them.
`GET /api/integrity/coverage` returns how many repositories the check covers, their files counted by content, how many of them were verified within the reverify interval and the open problems,
because the page `Storage > Integrity` shows how far the check got next to its switch.
Both filter by `kind` and by `path`, which matches any part of the path ignoring the case, so the files of one package are found without paging through the whole list.
Each file can be repaired with `POST /api/repositories/{type}/{name}/integrity/repair` and the body `{"path": ..., "action": ...}`, every repair is audited as `integrity.repair`.

- `verify` reads the file again right away, e.g. after the blob was restored from a backup.
- `refetch` fetches a cached file of a remote repository from its upstream again.
  Maven and generic repositories cache a file at its upstream path, the upstream copy restores the blob if it has the recorded digest and replaces the cached file otherwise,
  because the upstream decides the content of a cache.
  The other formats resolve the upstream url of a cached file through their metadata, so the cached file is removed and the next request fetches it again with the checksum verification of its format.
- `delete` deletes the file, a local file has to be uploaded again.

`POST /api/integrity/repair` with the body `{"action": ...}` applies `verify` or `refetch` to every problem matching `repository`, `kind` and `path`,
because after a restored disk or an upstream outage the same repair applies to all damaged files.
It handles at most 100 problems per call, because a verification reads each file and a larger batch would keep the request open for too long, and its answer has `remaining` to call it again.
`refetch` skips the files of repositories that are not remote and counts them as `skipped`.
`delete` is only possible per file, because deleting many files at once is too easy to do by mistake.

A remote repository with `integrity.repair` fetches a damaged cached file again as soon as the check found it, because a cached file can always be fetched again and the problem stays visible in the audit log.
Damaged local files are never changed by the check, only an administrator can decide whether a file is restored from a backup or deleted.

### Vulnerabilities
The job `vulnerabilities` asks OSV.dev for the known vulnerabilities of the stored package versions, of the packages in images and of the libraries a version bundles or depends on.
It is disabled by default, because it sends the names and versions of the packages to the OSV api, which an administrator has to agree to.
Enabled for a local repository, this includes the names of internal npm scopes, Maven groups and other private packages, also of those found inside images and archives, the description of the job says so as well.
Once it is enabled, every local and remote repository of a scanned type has the repository settings `jobs.vulnerabilities.enabled` (on by default) and `vulnerabilities.min-severity`.
The versions are queried with `POST /v1/querybatch` in batches of up to 1000 versions, and the details of every reported vulnerability with `GET /v1/vulns/{id}`.
The details are stored and only fetched again once OSV reports another modification time, because the same vulnerability affects many versions.
Requests are spaced to `vulnerabilities.requests-per-minute`, because the public api is shared and a large instance would otherwise send bursts.
The default of 600 is a compromise, because an image can have hundreds of vulnerabilities whose details are fetched one by one on the first scan.
`vulnerabilities.osv-url` points the scan to a mirror or to a fake api in tests, it only accepts an http or https url with a host, because a url without a scheme would only fail once the scan runs.
A run or a scan by hand that can not reach OSV fails with the address and the reason, e.g. a host name that can not be resolved, a refused connection, a timeout or a failed TLS handshake,
because the http client reports an unresolved host as a `ConnectException` without a message, which gave an administrator no hint that the server had no network.

| Type | OSV ecosystem and name |
| --- | --- |
| `maven` | `Maven`, `groupId:artifactId` |
| `pypi` | `PyPI`, the normalized project name |
| `npm` | `npm`, the package name |
| `nuget` | `NuGet`, the id and version in the spelling of the nuspec |
| `cargo` | `crates.io`, the crate name |
| `go` | `Go`, the module path and the version without its `v` |
| `debian` | `Debian:<release>` or `Ubuntu:<release>`, the source package and its version |
| `oci` | The ecosystems of the packages in the layers |

A Debian package is queried by the source package its control file names, because the advisories of Debian and Ubuntu name source packages.
The release is derived from the distribution of the pool path, the code names `jessie` to `duke` of Debian and `trusty` to `resolute` of Ubuntu with or without a suffix such as `-security`, `-updates` or `-backports` and the numbers themselves.
The aliases `stable`, `testing`, `unstable` and code names of other distributions are not scanned, because they move to another release over time and a wrong release reports wrong vulnerabilities.
The cached packages of a remote Debian repository have no distribution in their path and are not looked up themselves for the same reason, only the libraries they bundle are.
Generic repositories are not scanned, because a file has no package identity.
A remote repository scans its cached versions, a remote Maven repository derives them from the paths of its cached files, because it caches files without versions.
A virtual repository shows the findings of the members the caller can read instead of scanning the same versions again.

An own package is not known to OSV, so its vulnerabilities are those of what it contains, and a finding names the affected package as `component`.
The content of a version is read for three types:

- `oci`: The layers are combined to the file system of the image, so a file that a higher layer replaces or removes does not count.
  The scan reads the package databases of dpkg and apk (Debian, Ubuntu, Alpine, Wolfi and Chainguard), Java archives, installed npm and Python packages, the `deps.json` of .NET applications and the build information of Go binaries.
  An index reports the packages of all its stored platforms, because the tag of an image for several platforms names the index.
- `maven`: The libraries in a jar, war, ear or aar are found by the `pom.properties` Maven writes into every jar, those of nested jars included.
  A local version also reports the dependencies its pom declares with the scope `compile` or `runtime`, because every consumer gets them.
  The declared dependencies of a cached library are not reported, because a build loads them through the same repository, where they are versions of their own in the version the build selected.
- `debian`: The files a package installs are read like a layer.

What was found in a blob is stored by its digest, because its content never changes, so every layer is read once and images share the result of their base layers.
An image of a remote repository is scanned once its layers were pulled through the repository, until then it counts as not stored in the summary of the run.
Some packages are not found:

- Packages of rpm distributions, because their database is a binary format that needs a library of its own.
- Go binaries built before Go 1.18, because they only hold pointers to their build information.
- Libraries without a `pom.properties`, which many jars built by Gradle lack, because the file name of a jar does not name its group.
- Transitive dependencies and versions a parent pom or an imported bom sets, because resolving them needs the repositories the build uses.
- The dependencies of npm, PyPI, NuGet, Cargo and Go versions, because their metadata mostly names ranges and not the version that is installed.

A version without findings is therefore not proven to be free of vulnerabilities.
The package `linux-libc-dev` is left out, because it holds the headers of the kernel without its code and would report every vulnerability of the kernel.

A version is scanned again once `vulnerabilities.rescan-hours` passed, because vulnerabilities of old versions are published every day while their content does not change.
With `vulnerabilities.scan-new` a new version is queued and scanned right away, in addition to the schedule, so a new upload shows its vulnerabilities within seconds.
Every further pom, archive or Debian package of the version queues it again, because Maven uploads the files of a version one after the other.
A version can also be scanned by hand on its page or with `POST /api/repositories/{type}/{name}/vulnerabilities/scan` (admin).

Every finding keeps the OSV id, the aliases such as the CVE, a summary, the severity, the CVSS score and vector, the affected ranges and fixed versions of the package, the references and the times it was reported first and last.
The severity comes from the CVSS v3 vector, whose base score the server computes, then the severity the database names for a vulnerability with only a CVSS v4 vector, then a CVSS v2 vector and then the named severity.
The levels are `critical` from 9.0, `high` from 7.0, `medium` from 4.0, `low` below and `unknown` without any rating.
CVSS v4 scores are not computed, because they are defined by a lookup of 270 macro vectors and the advisories with a v4 vector name their severity as well.
A vulnerability that OSV no longer reports for a version is marked as resolved instead of being deleted, so the page of the version shows that it was reported before, and deleting a version deletes its findings.
`vulnerabilities.min-severity` hides the findings below a severity from the lists and the counts and does not announce them, they are still stored, so lowering it shows them again without a new scan.

The lists of packages and versions show the number of open vulnerabilities in the color of the highest severity, and the page of a version lists them with links to osv.dev.
The page `Vulnerabilities` lists the findings of every readable repository, filtered by repository, severity and state, and `GET /api/vulnerabilities` returns them.
The switch `Latest versions only` (`?latest=true`) leaves out the findings of older versions, because an old version keeps its vulnerabilities and would hide those that still need an update.
The switch is on by default in the web ui and the browser remembers its state, while the api returns the findings of every version unless `latest=true` is set.
The latest version is the one of the tag `latest`, otherwise the highest version that is not yanked, and for an image the version of the release tag that was pushed last, because its versions are digests without an order.
For administrators it shows the status of the scan above the findings, while the scan is switched on and timed on `Settings > Security` next to its settings,
because a failed or switched off scan would otherwise only show as a list that stays empty.
`GET /api/repositories/{type}/{name}/vulnerabilities?package=&version=` returns the findings of one version.
Every list only contains the versions the caller may read with the patterns of its grants.
New findings at or above the minimum severity fire the webhook event `vulnerability.found` with `package@version` as target and the ids, severities and aliases as `details`, once per scan of a version.

> Checked against the real OSV.dev api on 2026-12-15: `org.apache.logging.log4j:log4j-core` 2.14.1 reports Log4Shell (`GHSA-jfh8-c2jp-5v3q`, critical 10.0) with seven further vulnerabilities.
> Checked with images on 2026-12-21: `alpine:3.18.0` reports 22 vulnerabilities, `debian:12-slim` 109, `ubuntu:24.04` 47, `python:3.9-slim` 284 and `traefik/whoami:v1.10.1`, a Go binary without a distribution, 96.

### Client configuration
**Gradle**

```kotlin
repositories {
	maven {
		url = uri("https://repo.example.com/maven/releases")
		credentials {
			username = "ci"
			password = "<token>"
		}
	}
}
```

**Maven** (`settings.xml` server credentials with the repository id, the token is the password)

```xml
<server>
	<id>lartifactory</id>
	<username>ci</username>
	<password>token</password>
</server>
```

**pip / twine**

```bash
pip install --index-url https://ci:<token>@repo.example.com/pypi/pypi-local/simple/ my-package
twine upload --repository-url https://repo.example.com/pypi/pypi-local/ -u __token__ -p <token> dist/*
```

**npm** (`.npmrc`)

```ini
registry=https://repo.example.com/npm/npm-local/
//repo.example.com/npm/npm-local/:_authToken=<token>
```

**NuGet**

```bash
dotnet nuget push package.nupkg --source https://repo.example.com/nuget/nuget-local/v3/index.json --api-key <token>
```

For restores add the source with `packageSourceCredentials` (user name and token) to `nuget.config`.

**Cargo** (`.cargo/config.toml`)

```toml
[registries.lartifactory]
index = "sparse+https://repo.example.com/cargo/cargo-local/index/"
```

```bash
cargo login --registry lartifactory <token>
cargo publish --registry lartifactory
```

**Go** (`GONOSUMDB` keeps the internal modules away from the public checksum database, the token goes into `~/.netrc`)

```bash
go env -w GOPROXY=https://repo.example.com/go/go-local,https://proxy.golang.org
go env -w GONOSUMDB=example.com/team/*
printf 'machine repo.example.com\nlogin ci\npassword <token>\n' >> ~/.netrc
curl -u ci:<token> -T module.zip https://repo.example.com/go/go-local/example.com/team/lib/@v/v1.2.0.zip
```

**Docker / OCI** (the first component of the image name is the repository)

```bash
docker login repo.example.com -u ci
docker tag my-image:1.0 repo.example.com/oci-local/team/my-image:1.0
docker push repo.example.com/oci-local/team/my-image:1.0
```

**Debian / apt** (the token goes into `auth.conf`, so it never appears in the sources list)

```bash
curl -fsSL -u ci:<token> https://repo.example.com/debian/debian-local/public.key | sudo tee /etc/apt/keyrings/lartifactory.asc > /dev/null
echo "deb [signed-by=/etc/apt/keyrings/lartifactory.asc] https://repo.example.com/debian/debian-local stable main" | sudo tee /etc/apt/sources.list.d/lartifactory.list
printf 'machine https://repo.example.com/debian/debian-local\nlogin ci\npassword <token>\n' | sudo tee /etc/apt/auth.conf.d/lartifactory.conf > /dev/null
curl -u ci:<token> -T ./my-package_1.0-1_amd64.deb https://repo.example.com/debian/debian-local/pool/stable/main/
```

### OCI images
Docker only talks to `/v2/` at the root of a host and knows no path prefix,
so the OCI distribution api is served at `{base}/v2/{repo}/{image}/...` and the repository is the first component of the image name.
On a host mapped to an `oci` repository with `ARTIFACTORY_HOST_REPOSITORIES` the repository component is dropped (`docker.example.com/team/my-image`),
and `{base}/oci/{repo}/v2/` serves the same api for clients that support a path prefix.
Docker requires https for every registry except `localhost`, so a production server needs TLS in front of it or an `insecure-registries` entry in the Docker daemon.
Images, multi-arch indexes and other OCI artifacts (e.g. pushed with `oras`) are supported,
any OCI client works because the api follows the distribution spec instead of the Docker tooling.

Blobs (layers and configs) are stored once per repository and shared by all of its images, so a cross-image mount always succeeds.
A manifest is stored as version `sha256:{digest}` of the package `{image}` and tags are its dist tags,
which makes images, versions and tags show up in the web ui like the packages of the other types.
Tags are immutable like releases, moving an existing tag to another manifest returns `409 Conflict` unless the repository allows redeploys.
This is stricter than Docker Hub, but a moved tag silently changes what a deployment pulls, so it is opt-in per repository like every other redeploy.
Floating tags like `latest` are meant to move, so a repository can list them in `mutableTags` instead of allowing every redeploy,
e.g. `{"mutableTags": ["latest", "nightly", "*-dev"]}` lets these tags move while release tags like `1.2.3` stay immutable.
`*` matches any characters and `?` one character, an empty list removes the patterns and only `oci` repositories accept them.
The tags cosign stores signatures, attestations and SBOMs at (`sha256-<hex>.sig`, `.att`, `.sbom`) move to a manifest that keeps every layer descriptor of the current one unchanged,
because cosign adds a signature by pushing a new manifest with one more layer to the same tag, and a second signature would otherwise fail in every repository without redeploys.
A manifest that drops a layer or changes its descriptor is refused, so a caller that may push can not remove the valid signatures of a released image.
The whole descriptor counts and not only its digest, because cosign keeps the signature in the annotations of the descriptor and the layer blob is the unsigned payload.
A tag is checked and moved in the transaction that records the manifest, so two concurrent pushes of an immutable tag can not both succeed.
A caller that may not read the whole repository may only reference the blobs it uploaded for the image or that an image it may read references,
a digest from a build log of another image is answered like an unknown blob.
Deleting a manifest removes its tags, its layers stay until the maintenance job removes blobs no manifest references once they are older than a day.
The age protects a push in progress, which uploads all blobs before its manifest.
Chunked uploads are kept in memory and in a temporary file, an upload interrupted by a restart of the server has to be started again.
The server keeps at most 1024 open uploads and one user at most 64 of them, so a single account can not block the pushes of everyone else.
A blob that a manifest still references can not be deleted (`409`), because the image would be broken while its manifest is still served.

The registry uses the token flow of the distribution spec: an anonymous request is answered with a `Bearer` challenge pointing to `{base}/v2/token`.
A `Basic` challenge does not work, the Docker engine then aborts every request without stored credentials, so an anonymous pull from a `publicRead` repository would fail.
Without credentials the token endpoint hands out an anonymous token, which reads public repositories.
With credentials it returns the access token itself or, for a password, a session that is valid for one hour, so the password is never sent again.
A user keeps at most 50 of these sessions, the oldest are deleted, because the Docker engine requests a new token for every pull and push and the sessions table would otherwise grow without bound.
That session grants repository access like a token of the `DELETE` level but no administration,
because a credential stored by the Docker engine should not be able to manage the server.
Basic auth on the api endpoints keeps working for clients such as `curl`.

### Debian packages
A package is uploaded with `PUT {base}/debian/{repo}/pool/{distribution}/{component}/{file}.deb`.
Distribution and component are created by the first upload to them, so a repository needs no further setup.
The server reads name, version and architecture from the control file of the package and ignores the uploaded file name,
because apt resolves the control file and a mistyped file name would otherwise list a package under a wrong version.
The package is stored at `pool/{distribution}/{component}/{initial}/{package}/{package}_{version}_{architecture}.deb`,
which the response returns.
The distribution is part of the pool path, so one distribution can be cleaned up without touching the same package version in another.
Control archives compressed with gzip, xz or zstd (the Ubuntu default) and uncompressed ones are supported, the data archive is never unpacked.
A package that dpkg would refuse, such as a broken archive, members in the wrong order or a field set twice, is rejected with `400`,
because apt would list it and only fail when installing it.
With `allowRedeploy`, a version with an epoch replaces the file of the same version without epoch (`1:1.0` and `1.0` share `_1.0_`),
and the replaced version is deleted with it, because the Debian archive leaves the epoch out of file names as well.

The indexes below `dists/{distribution}/` are generated from the stored packages and kept in memory.
These are `InRelease`, `Release`, `Release.gpg`, and `Packages` and `Packages.gz` per component and architecture.
They are regenerated on the next request once a package of the distribution was added or deleted, whichever api changed it,
so deleting a version in the web ui or with `DELETE /api/repositories/{type}/{name}/packages` updates the indexes as well.
`Date`, `Last-Modified` and the signature time are the time of the generation and move forward with every change,
because apt revalidates `InRelease` with `If-Modified-Since` and ignores a `Release` that is not newer than the one it has.
A restart therefore makes clients download the indexes once more, even if nothing changed.
Every distribution has an index for each architecture in `ARTIFACTORY_DEBIAN_ARCHITECTURES` and for each architecture of its packages,
because apt ignores a repository whose `Release` does not list the architecture of the client.
Packages of the architecture `all` are listed in `binary-all` and in every `binary-{arch}`, as in the Debian archive,
so a repository with architecture independent packages only works on every architecture.
`Acquire-By-Hash` is enabled and the indexes of the last 10 generations stay reachable by hash,
so an `apt update` that runs while packages are published does not fail with a hash sum mismatch.
They are kept in memory, so a client that fetched `InRelease` right before a restart has to run `apt update` again.
A file is deleted with `DELETE` on its pool path and the `DELETE` level, the version disappears with its last file.

apt refuses unsigned repositories unless they are marked `trusted=yes`, so every Debian repository is signed.
One key signs all repositories, and it is served at `{base}/debian/{repo}/public.key` and shown with its fingerprint in the setup tab of the repository.
Without `ARTIFACTORY_DEBIAN_SIGNING_KEY` the server generates an RSA 3072 key into `debian-signing-key.asc` in `ARTIFACTORY_STORAGE_PATH` on first use.
Back it up, because a new key makes every client fail until it imports the new public key.
A configured or previously generated key is loaded at startup, so a wrong passphrase or a broken key stops the start.
Of a configured key, the newest subkey that may sign (key flag `S`, not revoked, not expired) signs, otherwise the primary key,
because apt rejects a signature of a key that is only allowed to certify.
apt sends credentials only from `/etc/apt/auth.conf.d`, and over plain http only if the `machine` entry includes the `http://` scheme.

### Go modules
A `go` repository implements the module proxy protocol of `GOPROXY`, so the go command resolves modules from it without access to their version control system.
It serves `{module}/@v/list`, `{module}/@v/{version}.info`, `.mod` and `.zip` and `{module}/@latest` below `{base}/go/{repo}/`.
Module paths and versions are case sensitive, so the protocol escapes every upper case letter as `!` and the lower case letter, `github.com/!azure/sdk` stands for `github.com/Azure/sdk`.
The module path is the package and the module version its version, which makes modules show up in the web ui like the packages of the other types.
A version consists of its zip, its `go.mod` and its `.info`, stored unescaped at `{module}/@v/{version}.zip`, `.mod` and `.info`, so the file list shows the names users know.
The list contains no pseudo-versions, because the protocol requires it, and `@latest` selects the version the way the go command selects it from a list:
the highest release, otherwise the highest pre-release, otherwise the highest pseudo-version, and a `+incompatible` version only if no compatible version of the same kind exists.
Only the download of the zip is counted, because the go command fetches the `go.mod` of every module of the module graph, also of the modules it never builds.

Go has no publish command, so a version is uploaded as its module zip with `PUT {base}/go/{repo}/{module}/@v/{version}.zip`,
the module path and the version escaped as in the protocol, because the same url then reads and writes a version.
The zip contains the files of the module below `{module}@{version}/`, the layout of `golang.org/x/mod/zip` that the go command downloads.
`git archive` builds such a zip from a tag of a repository that contains one module.
A `multipart/form-data` body carries the zip in the part `zip` and optionally the `go.mod` in `mod` and the `.info` in `info`.

```bash
git archive --format=zip --prefix=example.com/team/lib@v1.2.0/ -o lib.zip v1.2.0
curl -u ci:<token> -T lib.zip https://repo.example.com/go/go-local/example.com/team/lib/@v/v1.2.0.zip
# The same upload with the time of the commit in the .info
curl -u ci:<token> -X PUT -F zip=@lib.zip -F "info={\"Time\":\"$(git log -1 --format=%cI v1.2.0)\"}" https://repo.example.com/go/go-local/example.com/team/lib/@v/v1.2.0.zip
```

Without `mod` the `go.mod` is taken from the zip, and a module without one gets the `go.mod` the go command synthesizes for it, `module {path}`.
An uploaded `mod` has to equal the `go.mod` of the zip, because the go command reads the module graph from the `.mod`, builds with the zip and checks both against `go.sum`,
so it is only needed for a module without `go.mod` that wants another one than the synthesized.
Without `info` the `.info` has the time of the upload, an uploaded `info` can name the `Time` of the commit and an `Origin`, which `go list -m -json` shows.
The upload is checked like the go command checks a downloaded module, because a version the go command rejects would only fail later in every build that resolves it:

- The module path follows the rules of `golang.org/x/mod`, the first element is a lower case host name with a dot and a major version suffix `/vN` starts at `/v2`.
- The version is canonical, `v1.2.3`, a pre-release or a pseudo-version without build metadata except `+incompatible`, and its major version fits the major version suffix of the path.
- `+incompatible` marks a version from `v2` on of a module without major version suffix, it is only accepted for a zip without `go.mod`, as the go command requires.
- Every file is below `{module}@{version}/`, has a clean path with the characters the go command accepts and no name that is reserved on Windows, and no two paths differ only in case.
- The zip and the sum of its uncompressed files have at most 500 MiB, the `go.mod` and the `LICENSE` at most 16 MiB, the limits of the go command.
- The module directive of the `go.mod` names the uploaded module.

A violation is rejected with `400` and the reason.
Only the `go.mod` is read from the zip, the other files are never extracted, so a zip that declares wrong sizes can not make the server decompress more than the `go.mod`.
Released versions are immutable, uploading another zip as an existing version answers `409`.
Uploading the identical zip again answers `200` and changes nothing, so a retried CI job does not fail.
A version is deleted with `DELETE {base}/go/{repo}/{module}/@v/{version}` or `DELETE /api/repositories/{type}/{name}/packages` and the `DELETE` level.
Deleting is meant for a version that was uploaded by mistake and that nobody resolved yet.
The checksum of a version stays in every `go.sum` that lists it, and for a public module path in the checksum database,
so a version uploaded again with other content fails the builds that know the old one, and a broken release gets a new version and a `retract` directive instead.

`GOPROXY` is a list of proxies separated by commas, the go command asks the next one only if a proxy answers `404` or `410`.
A local repository is therefore listed before the public proxy, while a virtual repository with a remote member of the public proxy replaces both.
`direct` at the end of the list makes the go command clone a module that no proxy has from its version control system, which internal modules usually do not need.
The go command verifies every module against the checksum database `sum.golang.org` unless `GONOSUMDB` matches its path.
The checksum database does not know internal modules and answers that it can not find them, so `GONOSUMDB` has to cover the internal module paths, for example `example.com/team/*`.
`GOPRIVATE` sets `GONOSUMDB` as well, but also `GONOPROXY`, which makes the go command bypass every proxy for these modules,
so it only works with this server together with `GONOPROXY=none`.
`GOFLAGS=-insecure` was removed from the go command and `GOINSECURE` only applies to modules cloned from version control, a proxy url with `http://` needs neither.

The go command sends credentials only over https, from `~/.netrc` (or the file in `NETRC`), and since Go 1.24 from the command of `GOAUTH`.
The `login` is the user name and the `password` an access token, the `machine` is the host of the server and includes the port unless it is 443, because the go command looks the entry up by host and port.
Over http the go command neither sends a `.netrc` entry nor credentials in the proxy url (`refusing to pass credentials to insecure URL`),
so a server that is only reachable over http serves go clients from `publicRead` repositories only.
This is checked by `test/go/test.sh` with go 1.24.

### One host per ecosystem
With `ARTIFACTORY_HOST_REPOSITORIES` a repository can be served at the root of its own host, which allows urls like
`https://npm.example.com/@scope%2fname` or `https://pypi.example.com/simple/name/`:

```
ARTIFACTORY_HOST_REPOSITORIES=pypi.example.com=pypi-local,npm.example.com=npm-local,nuget.example.com=nuget-local,cargo.example.com=cargo-local
```

All hosts point to the same server (e.g. via nginx), the management api, `/health`, `/ui` and the api docs keep working on every host.
Only these exact paths are taken from the repository, so packages such as `healthcheck`, `swagger-ui` or a Maven group `api.example` stay reachable.
The mapping matches the `Host` header; if the proxy rewrites `Host` and forwards the original in `X-Forwarded-Host`,
set `ARTIFACTORY_TRUST_PROXY=true` so that header is used.
A repository can be named with its type, such as `npm.example.com=npm/libraries`.
Without the type the oldest repository with the name is served, so a mapping does not change when a repository of another type gets the same name.
## Authentication

- Users authenticate with their password (basic auth) or with tokens.
- Tokens are created with `POST /api/tokens` and can be used as password (basic auth with the user name of the token owner or `__token__`),
  as bearer token (npm), as `X-NuGet-ApiKey` (NuGet) or as raw `Authorization` header (Cargo).
  A token can be limited to a lower access level than its user and can expire.
  A token created without `level` gets `READ`, because a caller that forgets the field should get the least access and not the most.
  Tokens may additionally be restricted
  to an IP allowlist (`allowedIps`, a comma or whitespace separated list of IPs or CIDR ranges) and to a per minute
  request rate limit (`rateLimitPerMinute`); the server records when and from which IP each token was last used.
- Access levels per repository: `READ` (download), `WRITE` (publish, tags, yank, unlist) and `DELETE` (delete, unpublish).
  Permissions are granted to users or [groups](#groups-and-patterns) per repository or for all repositories with `*`,
  optionally restricted to a pattern of packages or paths. Administrators have full access.
- Administration and token management require the user password (basic auth) or a web ui session created with it.
  Tokens, including an admin's token, and sessions created with a token grant repository access only.
  They can not administer users, permissions or repositories and can not create, list or revoke tokens,
  so a leaked short-lived token can not be turned into a token that never expires.
  `GET /api/me`, the read endpoints of the repositories and `DELETE /api/repositories/{type}/{name}/packages` accept tokens,
  and the read endpoints answer anonymous callers for public repositories, which is what the guest mode of the ui uses.
- Failed password logins are counted per client address and user.
  After `ARTIFACTORY_LOGIN_MAX_FAILURES` failures the login responds with `429` for `ARTIFACTORY_LOGIN_LOCKOUT_MINUTES`,
  and an address is locked for all users after five times as many failures.
  Behind a reverse proxy the client address is only taken from `X-Forwarded-For` with `ARTIFACTORY_TRUST_PROXY=true`.
- Tokens created by `npm login` have the `WRITE` level and expire after `ARTIFACTORY_NPM_TOKEN_DAYS`, run `npm login` again afterwards.
  Publishing needs `WRITE` only, `npm unpublish` needs a token of the `DELETE` level created on the tokens page.
- Changing a password ends all other sessions of the user and keeps the tokens, because CI jobs depend on them.
  `revokeTokens` revokes the tokens in the same request, for a password change after a compromise.
- User names are unique without regard to case, because look-alike names such as `Admin` and `admin` mislead in permission lists.
- The last administrator can not lose the administrator privileges, so the server can not be locked out of its own management.
- Repositories are private by default, `publicRead` allows anonymous downloads.

### Groups and patterns
A group bundles users, a permission granted to a group applies to each of its members.
The level of a user in a repository is the highest level of its own grants and of the grants of its groups,
because grants only add access and a user that is also granted access on its own should never lose it by joining a group.
Groups are managed by administrators on the groups page of the web ui or with `/api/groups`,
the users page shows the groups of every user and where its access to each repository comes from (`GET /api/users/{username}/access`).
Group names follow the rules of user names and are unique without regard to case, for the same reason as user names.
A rename moves the members and the permissions of a group, and deleting a group deletes its permissions, its members keep their own.
Every change of a group, its members and the permissions is recorded in the audit log.
A group never grants administration, administration stays a flag of the user,
because a membership change would otherwise make an administrator without the user list showing it
and the protection of the last administrator would have to follow every group.
A token or a token session caps the level from a group the same way as the level from an own grant.

A grant can be restricted to a pattern, it then only applies to the packages or paths the pattern matches, a grant without pattern covers the whole repository.
Grants with different patterns are separate grants, granting again with the same pattern replaces the level of that grant.
The permissions of an existing installation become grants of their user on the whole repository on the first start of this version, so an update changes no access.
`*` matches any characters except `/`, `**` any characters including `/` and `?` one character except `/`, `a/**` also matches `a` itself and `a/**/b` also `a/b`.
The pattern is matched against the package name where the format has package names, so a grant covers a package with all of its versions, files and tags,
and against the path of a file in the path based Maven and generic repositories, which also covers remote and virtual repositories and generated files.
Names are compared the way the format compares them, so `Acme_*` and `acme-*` are the same PyPI pattern.

| Type      | Matched against                                         | Examples                                             |
|-----------|---------------------------------------------------------|------------------------------------------------------|
| `maven`   | the path of a file, a pattern without `/` is a group id | `com.example`, `com.example:lib-*`, `com/example/**` |
| `generic` | the path of a file                                      | `team-a/**`, `releases/*.zip`                        |
| `pypi`    | the project name in its PEP 503 form                    | `acme-*`                                             |
| `npm`     | the package name in lower case, a scope is part of it   | `@scope/*`, `acme-*`                                 |
| `nuget`   | the package id in lower case                            | `Acme.*`                                             |
| `cargo`   | the crate name in lower case with `_` equal to `-`      | `acme-*`                                             |
| `go`      | the module path, case sensitive                         | `example.com/team/**`                                |
| `oci`     | the image name below the repository                     | `team/*`, `team/**`                                  |
| `debian`  | the package name of the control file                    | `libacme*`                                           |

A Maven pattern without `/` is a group id with an optional `:artifactId` and covers everything below the folder of the group,
because a group id is how Maven users name their artifacts and the path form is still available for everything else.
`com.example` and `com.example.*` both cover `com/example/**`, `com.example:lib-*` covers the artifacts starting with `lib-`.
A checksum sidecar of Maven has the path of the file it belongs to, so `**/*.jar` also covers `lib-1.0.jar.sha1`.
Package based types match names instead of paths, because their urls and files contain the package in different places per format,
while the package name is what users of the format think in and what every request names.

A request that names a package or a path is denied with `403` if no grant covers it, whether it exists or not, so the answer does not reveal what exists.
A request that only names a file, such as a PyPI or Debian download, is answered with `404` if the caller may not read the package of the file,
because a `403` would confirm that a file of that name exists.
A list only contains what the caller may read and its counts only count that, which covers the web ui, `/api/summary`, `/api/packages`, `/api/files`, `/api/search`,
the package, file and folder lists of a repository and the searches and indexes of the formats.
A Maven package or version is listed if a pattern can match a file in its folder, its files are checked one by one,
because a path pattern can cover a single version or even a single file of a package.
The content of a repository that the caller can only read in part is filtered in memory,
so such a list loads all files of the repository, which is acceptable for the size of a team repository but slower than the database paging of a complete repository.

The generated indexes behave as follows when the caller may only read a part of a repository:

- `maven-metadata.xml` is served if the pattern covers its path and lists only the versions and plugins of readable files,
  so a build resolves the versions it may download and does not fail on the others.
- npm packuments, the simple api of PyPI, the flat container and registrations of NuGet, the sparse index of Cargo and the endpoints of a Go module exist per package
  and are served for the packages the caller may read, the PyPI project list, the npm, NuGet and Cargo searches and the OCI catalogs only list those.
- OCI blobs are shared by all images of a repository, a caller restricted to some images reads a blob only if a manifest of the named image references it
  and gets no cross image mount, because a blob of another image would otherwise be readable by its digest and a mount would reveal that it exists.
- The Debian indexes below `dists/` need read access to the whole repository, a pattern grant downloads, uploads and deletes the packages of the pool only.
  The indexes are signed, shared by all callers and served by hash, so a filtered index per caller would need a signature and a by-hash history per set of grants,
  and apt caches between client and server would mix them up.
  Packages for different audiences belong into separate Debian repositories instead.

A public repository stays readable as a whole for everyone, a pattern grant on it restricts writes and deletes only.
A virtual repository serves a path only from members that allow the caller to read it, so a pattern on a member also applies through the virtual repository.
A download ticket of the web ui is checked like any other request when it is used.
A folder delete in a path based repository deletes the files of the folder the caller may delete and keeps the others,
so the result does not depend on files the caller can not even see, and `DELETE /api/repositories/{type}/{name}/packages` deletes a package or version only if the caller may delete all of its files.
`GET /api/repositories` returns the highest level of the caller in `access` and `restricted: true` if that level applies to patterns only.

### Passwords, two-factor authentication and recovery

- Passwords are hashed with PBKDF2 and a random salt per password, after keying them with a server secret, the pepper (HMAC-SHA256).
  The salt makes equal passwords hash differently, and the pepper is kept out of the database,
  so a database dump alone is not enough to guess passwords offline.
  Without `ARTIFACTORY_PASSWORD_PEPPER` the server generates one into `pepper` in `ARTIFACTORY_STORAGE_PATH` on the first start.
  The pepper also encrypts the stored upstream passwords, webhook secrets and sftp secrets.
  Back the pepper up separately from the database, because without it no password, recovery code or authenticator secret verifies and no stored credential can be decrypted.
  To move a generated pepper into the environment, set `ARTIFACTORY_PASSWORD_PEPPER` to `base64:` followed by the content of that file,
  because the prefix decodes the value like the file, so it stays the same pepper even after the file is lost.
  Without the prefix a configured pepper is used as plain text, so a plain pepper that happens to be valid base64 keeps working.
  Any other value while the file exists stops the start, because it would silently invalidate every stored hash.
  Hashes from before the pepper still verify and are replaced with peppered ones on the next successful login,
  so existing installations need no migration step.
- Users add an email address on the account page.
  It is stored only after a code sent to it is entered, because an unverified address could send recovery mails to a stranger.
  The old address is told about a change, so a stolen session can not silently redirect the password recovery.
- Two-factor authentication supports an authenticator app (TOTP, 6 digits, 30 seconds) and codes sent by email.
  Enabling the first factor creates 8 recovery codes of the format `ABCD-EFGH`, they are shown once and only their hashes are stored.
  Each recovery code works once and new ones can be generated, which invalidates the old ones.
  Setting up, turning off and regenerating require the current password, so a stolen session alone can not change the second factors.
  With two-factor authentication these changes and a change of the email address also need a code of the authenticator app,
  a confirmation code by email (`POST /api/account/mfa/email/code`) or a recovery code,
  because the password alone must not be enough to turn off or redirect the second factors.
- With a second factor, `POST /api/session` answers the password with a challenge instead of a session,
  and `POST /api/session/mfa` completes it with a code.
  The password alone is then rejected for basic auth and `npm login`,
  because both would otherwise skip the second factor, so clients use access tokens instead.
  Wrong codes count towards the same login lockout as wrong passwords, and a challenge ends after 5 wrong codes.
  The first wrong code of a challenge sends a mail with the tried factor and the client address to the verified email address,
  because the correct password came from someone who may not be the user.
  Further wrong codes of the same challenge send no mail, so retries do not flood the mailbox, but every one is audited as `mfa.failed`.
  For these users the correct password does not reset the lockout counter, only a completed sign in does,
  because signing in again with the password would otherwise allow guessing codes without limit.
  If codes by email are the only factor, the server can not send mails and no recovery code is left,
  the sign in fails with a clear error, and an administrator has to reset the two-factor authentication.
- "Forgot password" on the sign in page sends a reset mail to the verified email address.
  The answer is the same whether the account exists or not, so the form does not reveal accounts or addresses.
  With `ARTIFACTORY_BASE_URL` the mail contains a link, otherwise a reset code to enter on the sign in page,
  because a link built from the request `Host` header could point to an attacker host.
  A user with an authenticator app also needs a code of it or a recovery code, the mail alone is not enough for that account.
  A reset ends all sessions of the user and optionally revokes all access tokens,
  which is not the default because CI jobs then need new tokens after an ordinary forgotten password.
- An administrator can turn off two-factor authentication of a user that lost every factor (`DELETE /api/users/{username}/mfa`).
- Sign in challenges, setups in progress, mail codes and reset links only live in memory,
  because they are short lived and a restart only means starting over.

## Management API

| Method                 | Path                                          | Description                                                                               |
|------------------------|-----------------------------------------------|-------------------------------------------------------------------------------------------|
| `GET`                  | `/api/me`                                     | The authenticated user                                                                    |
| `POST` `DELETE`        | `/api/session`                                | Sign in with the password or a token / sign out (web ui session)                          |
| `POST`                 | `/api/session/mfa`                            | Complete a sign in with a second factor (`totp`, `email`, `recovery`)                     |
| `POST`                 | `/api/session/mfa/email`                      | Send the sign in code of a challenge by email                                             |
| `GET`                  | `/api/account/security`                       | Email address and two-factor settings of the caller                                       |
| `POST`                 | `/api/account/email`                          | Send a verification code to a new email address (`/verify`, `/remove`)                    |
| `POST`                 | `/api/account/mfa/totp/setup`                 | Start setting up an authenticator app, `/enable` confirms it with a code                  |
| `POST`                 | `/api/account/mfa/email/enable`               | Turn on codes by email                                                                    |
| `POST`                 | `/api/account/mfa/email/code`                 | Send a code by email that confirms a change of the account security                       |
| `POST`                 | `/api/account/mfa/{method}/disable`           | Turn off `totp` or `email`                                                                |
| `POST`                 | `/api/account/mfa/recovery-codes`             | Replace the recovery codes                                                                |
| `GET` `POST`           | `/api/notifications`                          | List / create mail notifications of the caller                                            |
| `GET`                  | `/api/notifications/options`                  | The events the permissions of the caller allow and its address                            |
| `GET` `PUT` `PATCH` `DELETE` | `/api/notifications/{id}`                     | Get / replace / turn on or off / delete a mail notification of the caller                 |
| `POST`                 | `/api/notifications/{id}/test`                | Send the events of a mail notification with sample values to the caller                   |
| `GET` `POST`           | `/api/password-reset`                         | Whether recovery is available / request a reset mail (`/check`, `/complete`)              |
| `GET` `POST`           | `/api/repositories`                           | List / create repositories                                                                |
| `GET` `PATCH` `DELETE` | `/api/repositories/{type}/{name}`              | Get / update / delete a repository                                                        |
| `GET` `DELETE`         | `/api/repositories/{type}/{name}/packages`     | List packages and versions (`?q=&offset=&limit=`) / delete a package version              |
| `GET` `PATCH`          | `/api/repositories/{type}/{name}/settings`     | List / change the settings of a repository, e.g. the storage quota (admin)                |
| `GET`                  | `/api/repositories/{type}/{name}/files`        | List files (`?prefix=&offset=&limit=`)                                                    |
| `GET`                  | `/api/repositories/{type}/{name}/packages/{package}` | One package with its versions, tags and files                                             |
| `GET`                  | `/api/repositories/{type}/{name}/tree`         | Direct content of a folder (`?prefix=`)                                                   |
| `GET`                  | `/api/repositories/{type}/{name}/documents`    | README and LICENSE of a version (`?package=&version=`) or a generic folder (`?path=`)     |
| `POST`                 | `/api/repositories/{type}/{name}/promote`      | Copy or move versions into a local repository of the same type, see [Promotion](#promotion) |
| `POST`                 | `/api/repositories/{type}/{name}/upload`       | Upload without a package client (`multipart/form-data`), see [Uploads of the web ui](#uploads-of-the-web-ui) |
| `GET` `POST`           | `/api/repositories/{type}/{name}/trusted-keys` | List / add the public keys a repository verifies signatures with (admin), see [Signatures](#signatures) |
| `DELETE`               | `/api/repositories/{type}/{name}/trusted-keys/{fingerprint}` | Remove a trusted key (admin)                                                      |
| `GET`                  | `/api/repositories/{type}/{name}/signatures`   | Signature status of the files of a version (`?package=&version=`)                         |
| `GET`                  | `/api/repositories/{type}/{name}/signing-key`  | The public key the server signs the Debian indexes or Maven artifacts of a repository with |
| `GET`                  | `/api/summary`                                | Content counts per readable repository, newest versions, activity (`?repository=`)        |
| `GET`                  | `/api/packages`                               | Packages of all readable repositories (`?type=&repository=&q=&sort=&dir=&offset=&limit=`) |
| `GET`                  | `/api/files`                                  | Files of all readable repositories (`?type=&repository=&q=&sort=&dir=&offset=&limit=`)    |
| `GET`                  | `/api/search`                                 | Packages of all readable repositories by name (`?q=&limit=`)                              |
| `POST`                 | `/api/downloads`                              | Single use download ticket for one path                                                   |
| `GET` `POST`           | `/api/users`                                  | List / create users                                                                       |
| `PATCH` `DELETE`       | `/api/users/{username}`                       | Update (password, admin, revokeTokens) / delete a user                                    |
| `DELETE`               | `/api/users/{username}/mfa`                   | Turn off two-factor authentication of a user (admin)                                      |
| `GET`                  | `/api/users/{username}/access`                | Effective access per repository and the grants it comes from (admin)                      |
| `GET` `POST`           | `/api/groups`                                 | List / create groups with their members (admin)                                           |
| `GET` `PATCH` `DELETE` | `/api/groups/{name}`                          | Get / rename or describe / delete a group (admin)                                         |
| `PUT` `DELETE`         | `/api/groups/{name}/members/{username}`       | Add / remove a member of a group (admin)                                                  |
| `GET` `PUT` `DELETE`   | `/api/permissions`                            | List / grant / revoke grants of users and groups, optionally with a `pattern`             |
| `GET` `POST`           | `/api/tokens`                                 | List / create tokens                                                                      |
| `DELETE`               | `/api/tokens/{id}`                            | Revoke a token                                                                            |
| `GET`                  | `/api/audit`                                  | List audit log entries (admin, `?repository=&actor=&action=&from=&to=&limit=&offset=`)    |
| `GET` `POST`           | `/api/webhooks`                               | List / create webhooks (admin)                                                            |
| `GET`                  | `/api/webhooks/events`                        | List the events and the values a custom payload can include (admin)                       |
| `GET` `PATCH` `DELETE` | `/api/webhooks/{id}`                          | Get / update / delete a webhook (admin)                                                   |
| `POST`                 | `/api/webhooks/{id}/test`                     | Send a test ping, or `?event=` with sample values, and return the result (admin)          |
| `GET`                  | `/api/webhooks/{id}/deliveries`               | List recent delivery attempts of a webhook (admin)                                        |
| `GET` `PATCH`          | `/api/settings`                               | List / change the runtime settings of the instance (admin)                                |
| `GET`                  | `/api/jobs`                                   | List the scheduled jobs with their schedule and last run (admin)                          |
| `POST`                 | `/api/jobs/{name}/run`                        | Start a run of a job now, `202` while it runs, `409` if it is already running (admin)     |
| `GET` `POST`           | `/api/storage/locations`                      | List / create storage locations (admin), see [Storage locations](#storage-locations)      |
| `GET` `PATCH` `DELETE` | `/api/storage/locations/{id}`                 | Get / change / delete a storage location (admin)                                          |
| `POST`                 | `/api/storage/locations/{id}/test`            | Write, read back and delete a probe file (admin)                                          |
| `POST`                 | `/api/storage/locations/{id}/write-target`    | Write new blobs to the location (admin)                                                   |
| `POST`                 | `/api/storage/locations/{id}/sweep`           | Start a full sweep of the location now (admin), see [Storage sweeps](#storage-sweeps)    |
| `POST`                 | `/api/storage/locations/host-key`             | Fetch the SSH host key fingerprint of a server (admin)                                    |
| `GET` `POST`           | `/api/storage/migrations`                     | List / start storage migrations (admin), see [Storage migrations](#storage-migrations)    |
| `GET`                  | `/api/storage/migrations/{id}`                | Get a storage migration with its progress (admin)                                         |
| `POST`                 | `/api/storage/migrations/{id}/pause`          | Pause a migration, `/resume` and `/cancel` likewise (admin)                               |
| `GET`                  | `/api/storage/temp`                           | Number, size and oldest file of the temporary directory (admin)                           |
| `POST`                 | `/api/storage/temp/clear`                     | Delete temporary files older than `?minAgeMinutes=` (admin)                               |
| `GET`                  | `/api/integrity`                              | Damaged files of all repositories (admin, `?repository=&kind=&path=&offset=&limit=`), see [Storage integrity](#storage-integrity) |
| `POST`                 | `/api/integrity/repair`                       | Verify or fetch again every listed damaged file, at most 100 per call (admin, `?repository=&kind=&path=`) |
| `GET`                  | `/api/integrity/coverage`                     | Checked files and open problems of the integrity check (admin)                            |
| `GET`                  | `/api/repositories/{type}/{name}/integrity`    | Damaged files of a repository (admin, `?kind=&path=&offset=&limit=`)                      |
| `POST`                 | `/api/repositories/{type}/{name}/integrity/repair` | Verify, fetch again or delete a damaged file (admin)                                      |
| `GET`                  | `/api/vulnerabilities`                        | Vulnerabilities of all readable versions (`?repository=&type=&severity=&state=&q=&latest=&offset=&limit=`), see [Vulnerabilities](#vulnerabilities) |
| `GET`                  | `/api/repositories/{type}/{name}/vulnerabilities` | Vulnerabilities of a version (`?package=&version=`)                                       |
| `POST`                 | `/api/repositories/{type}/{name}/vulnerabilities/scan` | Scan a version now (admin)                                                              |
| `GET` `POST`           | `/api/backups`                                | List the archives of the backup directory / start an export (admin), see [Backup and restore](#backup-and-restore) |
| `GET` `DELETE`         | `/api/backups/{id}`                           | Get an archive with its progress and the report of its last import / delete it (admin)    |
| `GET`                  | `/api/backups/{id}/download`                  | Download an archive (admin, or a ticket of `/api/downloads`)                              |
| `POST`                 | `/api/backups/upload`                         | Upload an archive as the raw body (admin)                                                 |
| `POST`                 | `/api/backups/estimate`                       | Size of the blobs of an export and the free space of the backup directory (admin)         |
| `POST`                 | `/api/backups/{id}/inspect`                   | Read the manifest of an encrypted archive with its passphrase (admin)                     |
| `POST`                 | `/api/backups/{id}/import`                    | Import repositories of an archive or restore the instance (admin)                         |
| `POST`                 | `/api/backups/{id}/verify`                    | Read a whole archive without importing it (admin)                                         |

Users changing their own password also send `currentPassword`,
so a stolen web ui session alone can not be used to take over the account.
The package and file lists are paged, the total number of entries is returned in the `X-Total-Count` header.
A page holds at most 500 packages or 5000 files, so a single request can not load a whole large repository into memory.
The audit log and the cross repository package and file lists are paged the same way.
Errors of the management api are an `ErrorResponse` json object, the package protocols keep the plain text errors their clients expect.
A remote repository is created and updated with `remote.url`, `remote.cacheEnabled`, `remote.username`, `remote.password` and, for Debian, `remote.upstreamKey`,
the password is never returned, the response only says whether one is stored (`hasPassword`).
The upstream key is a public key and returned as `upstreamKey`, an empty `upstreamKey` removes it and an omitted one keeps it.
The full api is documented in `openapi.json` and served by Swagger UI at `/swagger`.

```bash
curl -u admin:password -X POST https://repo.example.com/api/repositories -H 'Content-Type: application/json' \
	-d '{"name": "releases", "type": "maven", "description": "Release builds"}'
curl -u admin:password -X POST https://repo.example.com/api/users -H 'Content-Type: application/json' \
	-d '{"username": "ci", "password": "a-long-password"}'
curl -u admin:password -X PUT https://repo.example.com/api/permissions -H 'Content-Type: application/json' \
	-d '{"repository": "*", "username": "ci", "level": "WRITE"}'
curl -u admin:password -X POST https://repo.example.com/api/groups -H 'Content-Type: application/json' \
	-d '{"name": "team-a", "description": "Team A", "members": ["ci"]}'
curl -u admin:password -X PUT https://repo.example.com/api/permissions -H 'Content-Type: application/json' \
	-d '{"repository": "npm-local", "group": "team-a", "pattern": "@team-a/*", "level": "WRITE"}'
curl -u ci:a-long-password -X POST https://repo.example.com/api/tokens -H 'Content-Type: application/json' \
	-d '{"name": "github actions", "level": "WRITE"}'
```

### Download statistics

Every download of a stored file is counted, and the time of the last download is kept.
The counts of a version and of a package are the sums of their files.
They are returned as `downloads` and `lastDownloadedAt` by the package, file and tree endpoints of the browse api,
and `/api/packages` and `/api/files` sort by them with `sort=downloads`.
A download is a `GET` that returns the file or a range starting at its first byte,
because `HEAD`, a revalidation answered with `304 Not Modified` and the further ranges of a resumed or parallel download transfer no new copy.
Generated content such as Maven metadata, checksums and package indexes is not counted, and neither is a file of a remote repository that is streamed without caching it,
because only stored files have statistics.
Of a Go module only the zip is counted, the `go.mod` and the `.info` are metadata that the go command fetches for the whole module graph.
A file of a virtual repository is counted at the member that stores it.
Downloads are counted in memory and written in one batch every 10 seconds and when the server stops,
because a database write per download would make every download wait for the database and contend on the row of a popular file.
The counts therefore appear with a delay of up to 10 seconds, and the downloads of the last seconds before a crash of the server are lost, which is acceptable for statistics.
A redeployed file keeps the count of its path, the statistics of deleted files are removed by the maintenance job.
The setting `downloads.statistics` turns the counting off, the stored counts are kept.

### Audit log

The audit log records administrative actions (repositories, users, groups and their members, permissions, tokens, webhooks, settings, trusted keys, jobs started by hand, package deletions and promotions, damaged files and their repairs, backups with their downloads, uploads and imports),
failed logins and the start of a lockout, and artifacts published or deleted through the package protocols.
Locked out attempts are not recorded one by one, because a flood of attempts would otherwise flood the table.
Entries older than `ARTIFACTORY_AUDIT_RETENTION_DAYS` are deleted by the maintenance job.

### Mail notifications

Every user can create mail notifications on the page `Notifications` of the web ui or with `/api/notifications`, up to 50 of them.
A notification has a name, an optional description, one or more events with optional conditions and the repositories it is about, and it can be turned off without deleting it.
The mails go to the verified email address in the layout of the account mails, so they need a configured mail server,
and a user without an address gets none.

The events are those of the [webhooks](#webhooks), and which of them a user can choose depends on its permissions:

| Events | Available to |
| --- | --- |
| `artifact.published`, `artifact.deleted`, `package.deleted`, `package.promoted`, `package.tagged`, `vulnerability.found` | Users that can read at least a part of a repository |
| `repository.created`, `repository.deleted`, `integrity.problem` | Administrators |

Each event of a notification can be narrowed down, a condition that is not set restricts nothing:

| Condition | Events | Meaning |
| --- | --- | --- |
| `pattern` | All but `repository.created` and `repository.deleted` | The packages or paths, in the syntax of the pattern of a grant |
| `minSeverity` | `vulnerability.found` | `low`, `medium`, `high` or `critical`, the worst new finding of the scan has to reach it |
| `mode` | `package.promoted` | `copy` or `move` |
| `kinds` | `integrity.problem` | Some of `missing`, `size` and `digest` |
| `types` | `repository.created`, `repository.deleted` | The types of the repository |

- The permissions are checked again when a mail is created, so a user that lost access gets no further mail without changing its notifications.
  A grant with a pattern only covers the events of the packages or paths it matches,
  and the source of a promoted version is only named to users that can read that repository.
- The events can be limited to single repositories (`repositories`), to all repositories of a type (`repositoryTypes`) or to both.
  A type also includes the repositories that are created later, so the notification does not have to be changed for a new one.
  `repository.created` only follows the types and ignores the single repositories, because a new repository can not be selected before it exists.
- Changes of the user itself are left out unless it includes them, because it already knows about them.
- An event that several notifications of a user react to is mailed once, because the second entry would tell nothing new.
- `POST /api/notifications/{id}/test` mails the events of a notification with sample values, at most every 15 seconds.
- Events are collected for `notifications.mail.delay` minutes after the first one and sent as one mail per user,
  because publishing a single version often stores several files.
  A mail lists at most 100 events and counts the others.
- Collected events only live in memory and are sent when the server stops, so only a crash loses them.
  At most 10000 events are collected at once and further ones are logged as missing, because the memory would otherwise grow without a limit.
  A mail that can not be sent is tried three times and then logged.

### Webhooks

Webhooks notify external services when something changes. Each webhook has a target url, an optional repository scope
(empty means all repositories), an optional set of event types (empty means all) and an optional signing secret.

Events: `artifact.published`, `artifact.deleted`, `package.deleted`, `package.promoted`, `package.tagged`, `repository.created`, `repository.deleted`, `integrity.problem`, `vulnerability.found`.

Deliveries are sent asynchronously as a JSON `POST` and retried a few times, the body is
`{"event":..., "repository":..., "target":..., "timestamp":...}`, `integrity.problem` and `vulnerability.found` add the field `details`.
The field `repository` has the name without the type, a custom payload can add the type with `{{repositoryType}}`.
This standard body can be replaced per event, see [custom payloads](#custom-payloads).
Each request carries `X-LArtifactory-Event`, `X-LArtifactory-Delivery` and, when a secret is configured,
`X-LArtifactory-Signature: sha256=<hmac>` (HMAC-SHA256 of the raw body).
All attempts of one delivery carry the same `X-LArtifactory-Delivery` id, so a receiver can recognize a retry.
Four deliveries run in parallel, so one slow target does not hold up the others, and an event that does not fit into the full queue is logged.
Webhooks scoped to a repository are deleted together with the repository.
The url, the events, the repository scope, the secret and the payloads can be changed with `PATCH /api/webhooks/{id}`, an empty `secret` removes it.
`POST /api/webhooks/{id}/test` sends a `ping`, or with `?event=` that event with sample values and the payload the webhook has for it.
A test request carries `X-LArtifactory-Test: true`, so a receiver does not mistake the samples for a real event.
The last delivery attempts are recorded and can be inspected in the web UI or via the API.

`package.tagged` is fired when a tag of an OCI repository is created or moved, by a push, the upload of an image tarball or a promotion, and its target is `image:tag`.
It is the event to deploy a new image with, because `artifact.published` is fired for every layer and manifest and does not know the tag.
A push that leaves the tag on the same manifest fires nothing, because there is nothing new to deploy,
and neither do the tags cosign stores signatures, attestations and SBOMs at, because they are no release of the image.
A multi-platform image fires it once for the tag and not per platform.
The dist tags of npm do not fire it.
This template sends the pull command with the tag and with the digest, the latter gets exactly the pushed image even if the tag moved again in the meantime:

```json
{
	"tag": "docker pull repo.example.com/{{repository}}/{{package}}:{{tag}}",
	"pinned": "docker pull repo.example.com/{{repository}}/{{package}}@{{digest}}"
}
```

#### Custom payloads

The dialog of a webhook has a page per event with a builder for the JSON body, because services like chat tools expect their own structure.
The builder edits objects, lists, texts, numbers, booleans and `null`, offers the values of the event and previews the body with sample values.
The body can also be edited as JSON, which is quicker for a structure copied from the documentation of the receiver.
The API takes the same body as `template` in `payloads`, an event without a template sends the standard body.
The `path` of an event is appended to the url of the webhook, so one webhook can serve a receiver that has an endpoint per event.

```json
{
	"url": "https://chat.example.com/hook",
	"events": ["package.promoted"],
	"payloads": [{
		"event": "package.promoted",
		"path": "/promotions",
		"template": {
			"content": "{{actor}} promoted {{package}} {{version}} to {{repository}}",
			"embeds": [{"title": "{{target}}", "color": 5195493}]
		}
	}]
}
```

- A template is a JSON object or list with at most 65536 characters and 20 levels, its texts can have placeholders.
- A text that is only one placeholder is replaced by the value with its JSON type, so numbers and objects are not turned into text.
- Dots reach into a value, `{{vulnerabilities.0.id}}` is the id of the first finding.
- A placeholder the event has no value for becomes `null`, or empty inside of a longer text.
- An object with exactly `$each` and `$item` becomes a list with the item for every entry of a value, and the entry is `{{item}}` inside of it.
  `{"$each": "vulnerabilities", "$item": {"id": "{{item.id}}"}}` is therefore a list of the ids of all findings.
  Repeated lists can be nested, all of them together have at most 10000 entries because nested lists multiply.
- A path has at most 512 characters and can have a query, which is added to the query of the url. A `ping` is always sent to the url itself.
- `PATCH` with `payloads` replaces all of them, an empty list restores the standard body and the url of every event.

| Event                                      | Placeholders besides `event`, `repository`, `target` and `timestamp`      |
|--------------------------------------------|---------------------------------------------------------------------------|
| `artifact.published`, `artifact.deleted`   | `actor`                                                                   |
| `package.deleted`                          | `package`, `version`, `actor`                                             |
| `package.promoted`                         | `package`, `version`, `source`, `mode`, `actor`                           |
| `package.tagged`                           | `package`, `tag`, `digest`, `actor`                                       |
| `repository.created`, `repository.deleted` | `type`, `actor`                                                           |
| `integrity.problem`                        | `details`, `kind`, `sha256`, `expectedSize`, `actualSize`, `actualSha256` |
| `vulnerability.found`                      | `details`, `package`, `version`, `vulnerabilities`, `count`, `severity`   |

`GET /api/webhooks/events` lists them with a description and a sample.

### Promotion
`POST /api/repositories/{type}/{source}/promote` copies or moves package versions into a local repository of the same type, for example from a staging repository into the releases,
so a tested build is released without building or uploading it again.
The body names the `target`, the `mode` (`copy` by default or `move`), the `packageName` and the `version` or several `versions`.

```bash
curl -u ci:<token> -X POST https://repo.example.com/api/repositories/maven/maven-staging/promote -H 'Content-Type: application/json' \
	-d '{"target": "maven-releases", "mode": "move", "packageName": "com.example:lib", "versions": ["1.4.0"]}'
```

The endpoint takes the package and the versions in the body instead of the path, because package names of npm, Go and OCI contain slashes that a path would have to encode.
The caller needs `READ` on the versions in the source, `DELETE` for a move, and `WRITE` on them in the target, each checked with the patterns of its grants.
The files are recorded in the target with the content of the source files, nothing is copied in the storage, because blobs are content addressed.
All versions of one request are promoted in one transaction, a conflict of one version leaves the target unchanged.
A file the target already stores with the same content is kept, so a repeated promotion answers `"changed": false` and changes nothing.
A file the target stores with other content is a conflict (`409`) unless the target allows redeploys, the same rule as for an upload,
and the storage quota of the target applies as well (`507`).
The derived content of every format (Maven metadata and checksums, npm packuments, the PyPI simple index, NuGet registrations, Cargo index lines, OCI tags and catalogs,
Debian indexes and Go version lists) is generated from the stored versions and files, so the target serves a promoted version right after the commit.

A promotion runs the checks an upload into the target runs, such as a required signature, because it records the files without the upload path of the format.
The source files are read again in the transaction of the promotion, a file that was deleted or replaced since the request started fails the promotion with `409`.

- Maven promotes the files of the version folder with their uploaded `.asc` signatures, checksum sidecars and `maven-metadata.xml` are generated by the target.
- npm copies the dist tags of the source that point to the version, `latest` only moves forward to a release above the current one,
  because promoting an older version or a pre-release should not change what installs resolve.
- OCI promotes a manifest with its config and layers, an index with its platform manifests, and the tags of the source that point to it.
  A version can also be given as a tag, an existing tag of the target is only moved if it allows redeploys or the tag matches its `mutableTags`.
  The signatures, attestations and SBOMs of a promoted manifest (its referrers and its cosign tag) are promoted with it,
  because they describe the promoted image and a target that requires signatures would otherwise refuse it.
- Debian promotes the packages of every architecture of the version, `distribution` and `component` move them into another one of the target.
- Cargo rejects a crate whose name only differs in `-` and `_` from a crate of the target and a version that only differs in its build metadata, like a publish.
- Yanked Cargo versions and unlisted NuGet versions stay yanked in the target, because new builds should not resolve them there either.
- A generic repository has no packages, it promotes the file or folder of `path` to `targetPath`, the path of the source by default.
  A caller that may only read a part of the folder promotes the files it can read.

A remote repository is a source as well, its cached versions are copied, which turns a proxied dependency into an approved copy of the own repository.
Only what is cached can be copied, an OCI image needs its layers, which are cached once the image was pulled through the repository.
The cached version of a Go module needs its zip, a missing `go.mod` or `.info` is created from the zip like for an upload.
Cached files of a remote Maven repository have no version, they are promoted by the folder of the version all the same.
Dependencies of a cached crate that name no registry get the registry of the upstream, in the target they would otherwise resolve against the target.
A cached Debian package has no distribution in its path, so it needs the `distribution` of the request.
Versions are only moved out of a local repository, a moved cached file would only be fetched again.
A promotion is audited as `package.promote` in the target and fires `package.promoted` with the target repository and `package@version` (or the path),
a move additionally records `package.delete` and fires `package.deleted` in the source.
The single event of a version instead of an `artifact.published` per file tells a receiver that a whole version arrived.
The web ui offers the promotion on the page of a version, on the page of a package for several versions and in the file browser of a generic repository.

### Uploads of the web ui
Local repositories have an upload page in the web ui for the `WRITE` level, it publishes artifacts of every type without a client tool.
It sends one `multipart/form-data` request per version (or per file of a generic repository) to `POST /api/repositories/{type}/{name}/upload`,
which publishes it with the validation and storage of the protocol of the type, because a browser can not speak the protocols of npm, PyPI, Cargo or OCI.
An upload is therefore checked like a publish of the native client, respects the immutability, the patterns of the grants, the storage quota and `ARTIFACTORY_MAX_UPLOAD_SIZE_MB`,
and is audited and announced to webhooks like such a publish.
The answer is `201` with the package and the version, or `200` if the identical files were already stored, so a repeated upload of the same files does not fail.
The page shows the progress and the result of every request with a link to the version.

| Type      | Fields and files                                                                                                                        |
| --- | --- |
| `maven`   | `file`, optional `pom`, `extra0` with `extra0.classifier` and `extra0.extension` and so on, `groupId`, `artifactId`, `version`, `packaging`, an extra `{file}.asc` is the signature of `{file}` |
| `generic` | `file` and `path`, a dropped folder keeps its structure below the target folder                                                         |
| `pypi`    | `file`, a wheel or a source distribution, optional `signature`, its detached OpenPGP signature                                         |
| `npm`     | `file`, a tarball of `npm pack`, optional `tag` (default `latest`)                                                                      |
| `nuget`   | `file`, a `.nupkg`                                                                                                                      |
| `cargo`   | `file`, a crate of `cargo package`                                                                                                      |
| `oci`     | `file`, a tarball of `docker save` or an OCI image layout, `image` and `tags`                                                           |
| `debian`  | `file`, a `.deb`, `distribution` and `component` (default `main`)                                                                       |
| `go`      | `zip`, `module`, `version`, optional `mod` and `info`, the same as the native upload                                                    |

The metadata is read from the files where the format has it, because a form that asks for it again could contradict the file.
PyPI takes the fields twine sends from the `METADATA` of a wheel or the `PKG-INFO` of a source distribution, NuGet the id and version from the nuspec,
npm builds the publish document from the `package.json` of the tarball and Cargo the index line from the normalized `Cargo.toml` of the crate.
Maven takes missing coordinates from the uploaded pom or the `pom.properties` that Maven writes into a jar, the web ui fills them in when a file is chosen.
Without a pom a minimal pom with the coordinates and the packaging is generated, because Maven and Gradle only warn about a missing pom but tools that read it fail.
A snapshot gets a timestamp and the next build number like a deploy of Maven, so clients resolve the newest snapshot.
Every file of a Maven upload is checked before the first one is stored, so a conflict does not leave a half published version.
An image tarball is read once, its files are stored as blobs and its manifests are recorded like a push.
The older layout of `docker save` has no manifest, an OCI image manifest with uncompressed layers is generated for its config and layers.
An index whose platform manifests are only partly in the tarball, as `docker save` writes it for a multi-platform image, is replaced by an index of the platforms it contains.
Without `tags` the tags the tarball names are used.

### README and LICENSE
The pages of a package and of a version show the README and the LICENSE of the version, `GET /api/repositories/{type}/{name}/documents?package=&version=` returns them.
Each format keeps them in another place:

- npm: the `readme` of the published metadata, otherwise the README of the tarball, and its LICENSE
- PyPI: the long description of the core metadata with its `Description-Content-Type`, the license files of the wheel or the source distribution, otherwise the declared license
- NuGet: the files the nuspec names in `readme` and `license`, otherwise the README and LICENSE at the root of the package, or the license expression
- Cargo: the files the `Cargo.toml` names in `readme` and `license-file`, otherwise those at the root of the crate, also `LICENSE-MIT` and `LICENSE-APACHE`
- Maven: the README and LICENSE at the root or in `META-INF` of the sources jar or the jar
- Go: the README and LICENSE at the root of the module zip
- Debian: `usr/share/doc/{package}/copyright` as LICENSE and a README in that folder
- Generic: the README and LICENSE in a folder, shown below the folder in the file browser (`?path=`)

The names `README.md`, `README.txt`, `README`, `README.rst`, `LICENSE.md`, `LICENSE.txt`, `LICENSE`, `LICENCE` and `COPYING` are recognized without regard to case.
A document is read up to 256 KiB and marked as truncated beyond, and only the selected entries of an archive are decompressed,
so a large or crafted archive can not make the server extract more than that.
The documents are extracted on the first view of a version and stored as text with a fingerprint of the files of the version, they are extracted again once the files change.
Extracting on the first view instead of at upload time gives the versions that existed before, the cached versions of remote repositories and promoted versions their documents the same way,
without a job that reads every artifact of an instance once.
The maintenance job deletes the documents of deleted versions.
The web ui renders Markdown files and shows every other document, also reStructuredText, as plain text.
The Markdown is turned into elements of the page, never into html, so a README can not inject markup or script, raw html is removed and its text kept.
Only absolute `http`, `https` and `mailto` links become links, they open in a new tab with `rel="noopener noreferrer nofollow"`,
because relative links point into the archive of the package and anchors would collide with the routing of the web ui.
Images are shown as a link to the image instead of being loaded, because the content security policy of the web ui blocks other origins and loading them would tell their host who views the package.

## Backup and restore
Administrators back up the whole instance or selected repositories into archives, download them, upload archives of another server and import them again.
Everything is available on the pages below `Backup` of the web ui and below `/api/backups`, and every step is audited as `backup.export`, `backup.download`, `backup.upload`, `backup.verify`, `backup.import` and `backup.delete`.
Only administrators can use it, because a full backup holds every account, token hash and secret of the instance.

### Archives
An export runs in the background and writes its archive into the backup directory `ARTIFACTORY_BACKUP_PATH` (`<storage>/backups` by default) instead of into the response,
because the archive of a large instance takes longer than a request may stay open, it can be downloaded several times and it survives a broken connection.
The list of archives shows the size, the state and the progress in bytes of a running export or import, and `GET /api/backups/{id}` returns the same for one archive.
Exports and imports run one after the other on one thread, so a backup never competes with a second one for the database and the disk, and an import never reads an archive that is still written.
Every archive has a file `<id>.json` next to it with its state and the report of its last import, so the list survives a restart, and an operation that a restart interrupted is marked as failed.
An export that does not fit on the disk of the backup directory with a reserve of 256 MiB fails right after its snapshot, because it would otherwise fail after hours of writing and leave the disk full meanwhile.
`POST /api/backups/estimate` with the body of an export returns the size of its blobs and the free space, so the web ui shows before the start whether it fits.

An archive is a single tar file that is written as a stream and never held in memory.
It starts with `manifest.json`, which holds the format version of the archive, the server version, the version of the last database migration, the time of the snapshot,
the repositories with their type, class and members, the options, the number of rows per table and the number and size of the blobs.
The manifest comes first, so an import checks the archive before it reads the rest.
The secrets of a full backup follow below `secrets/`, then every blob once below `blobs/{sha256}`, then the rows of each table as json lines below `data/{table}.jsonl`.
A blob is stored once however many files of the archive share it, because the storage is content addressed and the archive keeps that property.
The rows are json and not a database dump, because a later server reads them by column name, while a dump is bound to the schema and the version of PostgreSQL it was taken with.

The rows are read in one read only transaction with `REPEATABLE READ`, which in PostgreSQL reads every table from the snapshot of the first query.
Uploads and deletions continue while the export runs, and the archive still holds one consistent state in which every file has its version and its blob.
The transaction only lasts while the rows and the list of blobs are read, because an open snapshot keeps PostgreSQL from removing dead rows for the hours a large archive takes.
Blobs never change, so reading them after the rows reads the content the rows name.
The archive and the rows written next to it are only readable by the owner of the server process, because a full backup carries every secret of the instance.
Files the integrity check reports as missing or damaged are listed as warnings of the export, because an import skips damaged content and the damage would otherwise only show on the restored server.
A file deleted after the snapshot would release its blob, so the export holds the deletion of blobs until it is written, and the next maintenance run removes what was kept meanwhile.

A full backup holds the repositories with their settings, members, upstream configuration and content, the users with their two-factor secrets, recovery codes and mail notifications,
the groups, the grants, the token hashes, the webhooks with their signing secrets, the runtime settings and the trusted keys.
It also holds the password pepper and the generated Debian and Maven signing keys, because the restored password hashes, recovery codes and two-factor secrets only verify with the pepper,
and clients that trust the signing keys would reject indexes and signatures of a new key.
A key configured with `ARTIFACTORY_DEBIAN_SIGNING_KEY` or `ARTIFACTORY_MAVEN_SIGNING_KEY` is not part of the backup, the restored server has to be configured with it as well, and the export warns about it.
Sessions are left out, because they belong to the browsers of the running instance, and so are download tickets, which only live in memory.
The deliveries of webhooks, the results of signature checks, the integrity results and the vulnerability results are left out as well, because they are history or are computed again from the restored files.
The audit log and the download statistics are carried by default and can be left out, because the instance runs without them and the audit log can be large.
The cached content of remote repositories, their files and the cached metadata documents, is left out by default, because it can be fetched from the upstream again, and its configuration is always carried.

A backup of selected repositories holds their configuration, settings, trusted keys and content, and by default the grants on them.
The manifest lists the users and groups the grants name in `grantSubjects`.
An import only grants the users and groups the administrator selects in `grantSubjects`, because a user or group is matched by name and an `alice` of another server may be someone else here.
The grants of other subjects and of users or groups that do not exist on the importing server are skipped with a warning.
An archive of repositories that is not encrypted leaves out the upstream passwords of remote repositories with a warning, the importing administrator sets them again.
A virtual repository is carried with the names of its members, a member that is neither part of the import nor exists on the importing server is left out with a warning.
Webhooks scoped to a repository are only part of a full backup, because a webhook with its secret is configuration of the instance and not of the repository.

### Encryption
An export can be encrypted with a passphrase of at least 12 characters.
The key is derived with PBKDF2-HMAC-SHA256 with 600000 iterations and a random salt, and the archive is encrypted with AES-256-GCM in segments of 1 MiB.
A single GCM operation over the whole archive would have to be buffered completely before its tag can be checked, the segments are checked one by one while the archive is streamed,
and the number of each segment and a flag on the last one are part of the nonce, so reordered, dropped or truncated segments are rejected.
The passphrase is never stored, an import of an encrypted archive needs it again, and a lost passphrase can not be recovered.
An unencrypted full backup is as sensitive as the server itself, because the pepper and the upstream passwords are in it in plain form.
The archive carries the upstream passwords and webhook secrets decrypted, and an import encrypts them with the pepper of the importing server,
because an import of repositories into another server could not decrypt them with a pepper it does not have.
A full backup without passphrase is therefore only written with `"confirmUnencrypted": true`, so it is never written by accident.

### Upload and import
`POST /api/backups/upload` takes the archive as the raw body and streams it into the backup directory.
`ARTIFACTORY_MAX_UPLOAD_SIZE_MB` does not apply, because a backup is larger than any of its artifacts, the free space of the disk of the backup directory is the limit instead.
The upload is refused with `507` if its declared length does not fit, or once the written bytes reach the free space minus a reserve of 256 MiB for an upload without length.
An archive that is not encrypted is checked right away by reading its manifest.
An encrypted upload is checked when it is imported, or earlier with `POST /api/backups/{id}/inspect` and its passphrase, which keeps the manifest so its repositories can be selected.
Archives of an older format version or an older schema are imported, a column the archive does not have gets its default.
An archive of a newer format or a newer schema is refused, because its rows may need columns this server does not know, so the server has to be updated first.

`POST /api/backups/{id}/verify` reads the whole archive in the background without importing it, its result appears as `lastVerify` of the archive.
It decrypts the archive, compares every blob with its sha256 and counts the rows of every table against the manifest,
because a backup that is only read once it is needed may turn out to be damaged or incomplete when it is too late to write another one.
It writes nothing, so it needs neither disk space nor a transaction and can check an archive of another server before it is imported.

`POST /api/backups/{id}/import` starts an import in the background, its report appears as `lastImport` of the archive.
The archive is read once as a stream, every blob is verified against its sha256 before it is stored, and a blob this server already stores is only verified and not written again.
A stored blob the integrity check reports as damaged is replaced with the copy of the archive if that copy matches its digest, because that is what a restore after a damaged disk is for.
An imported repository whose files exceed its storage quota is reported with a warning, because the rows are written without the checks of an upload.
All rows are written in one transaction, so a failed import, a wrong passphrase or a damaged archive changes no row.
The number of rows per table is compared with the manifest, because a tar archive that is cut off between two entries looks complete otherwise.
A file whose blob is missing from the archive is skipped with a warning instead of being recorded without content.
The blobs of repositories that are skipped are stored all the same, because the blobs come before the rows in the archive, and the maintenance job removes them once they are unreferenced.
After the import the cached values of the imported repositories are dropped, and everything that is generated from the rows,
such as Maven metadata, npm packuments, the PyPI simple index, OCI tags and catalogs, Debian indexes and Go version lists, is served from the imported rows right away.

The mode `repositories` imports repositories of any archive, all of them or those of `repositories`, so a single repository can also be restored from a full backup.
`conflict` decides what happens to a repository whose name exists for the same type, so an import never deletes anything that was not asked for:

- `skip`, the default, keeps the existing repository and leaves out the one of the archive.
- `rename` imports it as `{name}-imported`, or with a number if that name exists as well.
- `replace` deletes the existing repository with its content and imports the one of the archive,
  but only if both have the same class, because a remote or virtual repository can not take over the content of a local one, a mismatch is skipped with a reason in the report.
  What refers to the repository from outside the archive is kept, its grants, the webhooks scoped to it and its membership in virtual repositories,
  because the imported repository keeps the id of the replaced one.

The mode `full` restores the whole instance from a full backup and replaces every repository, user, group, grant, token, webhook and setting.
It is meant for a new, empty instance, and an instance that holds more than its initial administrator is only replaced with `"confirm": true`, because a restore by mistake would lose everything.
The restored users replace the existing ones and every session ends, so everybody signs in again with the restored accounts, including the administrator that started the restore.
A generated pepper is replaced with the pepper of the backup.
A pepper configured with `ARTIFACTORY_PASSWORD_PEPPER` is kept, and a restore whose pepper differs from it is refused, because none of its passwords would verify,
set the variable to `base64:` followed by the content of `secrets/pepper` of the archive, or remove it.
The generated signing keys are replaced as well, and the Debian indexes and the signatures of remote Debian repositories are signed again with the restored key on their next request.
The restored runtime settings apply right away, including the schedule of the jobs.

### Scheduled backups
The job `backup` writes a backup into the backup directory in its interval, once a day by default, and keeps the newest `backup.keep` scheduled backups.
It is disabled by default, because a backup needs as much disk as the content of the instance.
It writes a full backup, or a backup of the repositories of `backup.repositories`, with the options `backup.include-audit`, `backup.include-statistics` and `backup.include-cache`.
Scheduled backups are encrypted with `ARTIFACTORY_BACKUP_PASSPHRASE` if it is set, the passphrase is an environment variable and not a runtime setting, because a setting would store it in the database it protects.
The passphrase of an export is independent of it, an export without passphrase is not encrypted even if the variable is set, because an archive handed to someone else should not carry the passphrase of all scheduled backups.
An export, an inspection and an import can use the passphrase of the server with `"useServerPassphrase": true` instead of `passphrase`,
so a scheduled backup is opened and a manual one is encrypted like the scheduled ones without the administrator knowing the passphrase, it is never sent to the client.
Without it the summary of every run warns that the backup is not encrypted.
Exports, uploads and imports are never deleted by the job, only the oldest scheduled backups.
The backup directory should be on another disk or be copied off the server, because a backup on the disk of the storage is lost with it.

### Backup and restore with curl
A full backup encrypted with a passphrase, downloaded once it is completed:

```bash
curl -u admin:password -X POST https://repo.example.com/api/backups -H 'Content-Type: application/json' \
	-d '{"kind": "full", "includeAudit": true, "passphrase": "a long backup passphrase"}'
# {"id": "20261215-120000-a1b2c3", "status": "queued", ...}
curl -u admin:password https://repo.example.com/api/backups/20261215-120000-a1b2c3
# repeat until "status" is "completed", "progress" reports the bytes written so far
curl -u admin:password -o backup.tar.enc https://repo.example.com/api/backups/20261215-120000-a1b2c3/download
```

A backup of two repositories without their grants and with the cached content of the remote one:

```bash
curl -u admin:password -X POST https://repo.example.com/api/backups -H 'Content-Type: application/json' \
	-d '{"kind": "repositories", "repositories": ["maven-releases", "maven-central"], "includeGrants": false, "includeCache": true}'
```

The restore into a new, empty server, whose administrator is the one of the backup afterward:

```bash
curl -u admin:new-password -X POST https://new.example.com/api/backups/upload -H 'Content-Type: application/octet-stream' -T backup.tar.enc
# {"id": "20261216-080000-d4e5f6", "encrypted": true, ...}
curl -u admin:new-password -X POST https://new.example.com/api/backups/20261216-080000-d4e5f6/import -H 'Content-Type: application/json' \
	-d '{"mode": "full", "passphrase": "a long backup passphrase"}'
curl -u admin:password https://new.example.com/api/backups/20261216-080000-d4e5f6
# "lastImport" holds the report once its "status" is "completed" or "failed"
```

The import of one repository of a backup under a new name:

```bash
curl -u admin:password -X POST https://repo.example.com/api/backups/20261215-120000-a1b2c3/import -H 'Content-Type: application/json' \
	-d '{"mode": "repositories", "repositories": ["maven-releases"], "conflict": "rename", "passphrase": "a long backup passphrase"}'
```

`-T` streams the file from the disk, while `--data-binary @file` reads the whole archive into the memory of curl first.

## Development

```bash
./gradlew run          # start the server
./gradlew test         # run the unit and integration tests
./gradlew shadowJar    # build a fat jar into build/libs
```

`./gradlew compileJava` also regenerates `openapi.json` from the `@OpenApi` annotations.
The GitHub workflow in `.github/workflows/build.yml` runs the type check of the ui and all tests on every push and pull request.
The integration tests start the server against a PostgreSQL container with Testcontainers and are skipped if no docker daemon is available.
`docker-compose.db.yml` starts the development database with the fixed password `artifactory` and publishes it on `127.0.0.1` only, because other hosts of the network must not reach it.
Swagger UI is served at `/swagger`, the health endpoints below are served at `/health`.

### Health probes

| Path            | Checks                 | Status codes                                     | Use for                                |
|-----------------|------------------------|--------------------------------------------------|----------------------------------------|
| `/health`       | database (aggregate)   | `200` when the database is reachable, else `503` | dashboards, load balancers             |
| `/health/live`  | nothing (process only) | `200`                                            | liveness probe (restart the container) |
| `/health/ready` | database               | `200` when ready, `503` when not                 | readiness probe (route traffic)        |

Liveness never touches the database, so a database outage does not cause the container to be restarted.
Readiness returns `503` while the database is unreachable, so load balancers stop sending traffic until it recovers.
### Repository tests
`test/` contains a package for every repository type and a script that publishes, downloads, lists and installs them
with the native clients (gradle, mvn, twine, pip, npm, dotnet, cargo, go, docker) against a running server:

```bash
docker compose -f docker-compose.db.yml up -d
./gradlew run
ARTIFACTORY_URL=http://localhost:8080 ARTIFACTORY_ADMIN_PASSWORD=admin ./test/run.sh            # all types
ARTIFACTORY_URL=http://localhost:8080 ARTIFACTORY_ADMIN_PASSWORD=admin ./test/run.sh npm cargo  # selected types
```

The script recreates the test repositories and the users `lat-ci` and `lat-reader`, so do not run it against a production server.
## Docker

```bash
docker build -t lartifactory .
docker run -p 8080:8080 -v lartifactory-data:/data -e ARTIFACTORY_DB_PASSWORD=... -e ARTIFACTORY_ADMIN_PASSWORD=... lartifactory
```

The container runs as the unprivileged user `artifactory` (uid and gid `10001`) and checks `/health` with a docker health check.
A data volume created by an older image belongs to root and has to be handed over once,
for example with `docker run --rm -v lartifactory-data:/data alpine chown -R 10001:10001 /data`.
The database password has no default and is required.
The heap may grow to 75 % of the container memory limit (`JAVA_TOOL_OPTIONS`), override it to change the heap size.
The image uses G1 with a periodic collection after 30 seconds without a collection,
so unused heap is returned to the system after a load peak instead of staying reserved until the next restart.
Without it the JVM picks the serial collector in a container with less than 2 CPUs or 2 GB of memory,
which keeps its peak heap for good.
