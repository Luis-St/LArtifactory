import type {Json} from './webhookTemplate';

/** The order types are listed in everywhere in the ui */
export const REPOSITORY_TYPES = ['generic', 'maven', 'nuget', 'cargo', 'npm', 'pypi', 'go', 'oci', 'debian'] as const;
export type RepositoryType = (typeof REPOSITORY_TYPES)[number];

/**
 * The types shown in the navigation and the type tabs. Signed in users see every type, a guest only sees the types
 * of the public repositories, the others would always be empty for them.
 */
export function visibleTypes(repositories: { type: RepositoryType }[] | undefined, guest: boolean): RepositoryType[] {
	if (!guest) {
		return [...REPOSITORY_TYPES];
	}
	return REPOSITORY_TYPES.filter(type => (repositories ?? []).some(repository => repository.type === type));
}

/**
 * Orders repositories by type (in the order of REPOSITORY_TYPES), then by name.
 */
export function sortRepositories<T extends { name: string; type: RepositoryType }>(repositories: T[]): T[] {
	return [...repositories].sort((a, b) => REPOSITORY_TYPES.indexOf(a.type) - REPOSITORY_TYPES.indexOf(b.type) || a.name.localeCompare(b.name));
}

/**
 * The unique readable form of a repository, type/name, which is how the api refers to it, repositories of different types can have the same name.
 */
export function repositoryRef(repository: { type: string; name: string }): string {
	return `${repository.type}/${repository.name}`;
}

/** The name in a reference, for places that show the type next to it. */
export function repositoryName(reference: string): string {
	return reference.substring(reference.indexOf('/') + 1);
}

/** The types that can be remote (proxy) and virtual (group) repositories, every type can. */
export const PROXYABLE_TYPES: RepositoryType[] = ['maven', 'generic', 'npm', 'pypi', 'nuget', 'cargo', 'go', 'oci', 'debian'];

/** An example upstream url per proxyable type, shown as placeholder and hint of the upstream url. */
export const UPSTREAM_EXAMPLES: Partial<Record<RepositoryType, string>> = {
	maven: 'https://repo1.maven.org/maven2',
	generic: 'https://example.com/files',
	npm: 'https://registry.npmjs.org',
	pypi: 'https://pypi.org/simple',
	nuget: 'https://api.nuget.org/v3/index.json',
	cargo: 'sparse+https://index.crates.io/',
	go: 'https://proxy.golang.org',
	oci: 'https://registry-1.docker.io',
	debian: 'http://deb.debian.org/debian',
};

/** What the upstream url of a remote repository has to point to, per proxyable type. */
export const UPSTREAM_HINTS: Partial<Record<RepositoryType, string>> = {
	maven: 'Base url of the Maven repository to proxy',
	generic: 'Base url the requested paths are appended to',
	npm: 'Url of the npm registry to proxy',
	pypi: 'Url of the simple index, a url without path gets /simple appended',
	nuget: 'Url of the V3 service index (index.json)',
	cargo: 'Url of the sparse index, with or without sparse+',
	go: 'Url of the GOPROXY to proxy, its checksum database proxy is passed through as well',
	oci: 'Url of the registry without /v2/, official Docker Hub images get library/ added',
	debian: 'Url of the apt repository, the directory that contains dists/ and pool/',
};

/** What the upstream key of a remote Debian repository does. */
export const UPSTREAM_KEY_HINT = 'Optional armored public key of the upstream (e.g. from /usr/share/keyrings). With a key the upstream Release is verified and signed again with the key of this server, without one it is passed through and clients need the upstream key';

/** npm, Cargo and Go forbid overwriting a published version, the server rejects allowRedeploy for them. */
export const IMMUTABLE_TYPES: RepositoryType[] = ['npm', 'cargo', 'go'];

export const ACCESS_LEVELS = ['READ', 'WRITE', 'DELETE'] as const;
export type AccessLevel = (typeof ACCESS_LEVELS)[number];

export interface Principal {
	username: string;
	/** Whether the user is an administrator, also true when signed in with a token, which does not grant administration. */
	admin: boolean;
	tokenLevel: AccessLevel | null;
}

/**
 * Whether the principal may use the administration. The server denies it to tokens and token sessions, even of an administrator,
 * so the ui only offers it when signed in with a password.
 */
export function canAdminister(principal: Principal | null | undefined): boolean {
	return principal?.admin === true && principal.tokenLevel === null;
}

/** Whether an access level includes another one, each level includes the lower ones. */
export function includesLevel(level: AccessLevel | null | undefined, required: AccessLevel): boolean {
	return level != null && ACCESS_LEVELS.indexOf(level) >= ACCESS_LEVELS.indexOf(required);
}

export interface Health {
	status: string;
	database: string;
	/** Whether the server serves the OpenAPI spec and the Swagger ui. */
	apiDocs: boolean;
}

export const REPOSITORY_CLASSES = ['LOCAL', 'REMOTE', 'VIRTUAL'] as const;
export type RepositoryClass = (typeof REPOSITORY_CLASSES)[number];

export interface RemoteInfo {
	url: string;
	cacheEnabled: boolean;
	username: string | null;
	hasPassword: boolean;
	/** The public key a Debian upstream is verified with, null if its indexes are passed through unchanged. */
	upstreamKey: string | null;
}

export interface Repository {
	id: string;
	/** Only unique among the repositories of the same type, see repositoryRef. */
	name: string;
	type: RepositoryType;
	description: string | null;
	publicRead: boolean;
	allowRedeploy: boolean;
	/** Tag patterns of an OCI repository whose tags can be moved without allowing redeploys, e.g. latest. */
	mutableTags: string[];
	createdAt: string;
	url: string;
	kind: RepositoryClass;
	remote: RemoteInfo | null;
	members: string[];
	/** The highest access level of the caller, null for an anonymous reader of a public repository. */
	access: AccessLevel | null;
	/** Whether the access level only applies to the packages or paths matching the patterns of the grants of the caller. */
	restricted: boolean;
	/** The storage quota in bytes, null for no limit. */
	maxSize: number | null;
}

/** How often a file, or summed up the files of a version or a package, was downloaded. */
export interface Downloads {
	downloads: number;
	lastDownloadedAt: string | null;
}

export interface PackageVersion extends Downloads {
	version: string;
	yanked: boolean;
	createdAt: string;
	createdBy: string | null;
	/** The open vulnerabilities, null if the version was not scanned. */
	vulnerabilities: VulnerabilitySummary | null;
}

export interface Package extends Downloads {
	name: string;
	versions: PackageVersion[];
	tags: Record<string, string>;
	/** The open vulnerabilities of the versions, each counted once, null if no version was scanned. */
	vulnerabilities: VulnerabilitySummary | null;
}

export interface FileEntry extends Downloads {
	repository: string;
	path: string;
	packageName: string | null;
	version: string | null;
	size: number;
	sha256: string;
	sha1: string;
	md5: string;
	contentType: string;
	createdAt: string;
	createdBy: string | null;
}

export interface User {
	username: string;
	admin: boolean;
	createdAt: string;
	email: string | null;
	mfaEnabled: boolean;
	/** The groups the user is a member of. */
	groups: string[];
}

export interface Group {
	name: string;
	description: string | null;
	createdAt: string;
	members: string[];
}

/** Second factors that complete a sign in. */
export type MfaMethod = 'totp' | 'email' | 'recovery';

/** Answer of a correct password of a user with two-factor authentication, a code completes the sign in. */
export interface MfaChallenge {
	mfaRequired: true;
	challenge: string;
	methods: MfaMethod[];
	emailHint: string | null;
	expiresAt: string;
}

/** An event of a mail notification with its conditions, a missing condition restricts nothing. */
export interface NotificationEvent {
	event: string;
	/** The packages or paths, like the pattern of a grant. */
	pattern?: string | null;
	minSeverity?: string | null;
	kinds?: string[] | null;
	types?: string[] | null;
	mode?: string | null;
}

export interface NotificationRequest {
	name: string;
	description: string | null;
	active: boolean;
	events: NotificationEvent[];
	/** Single repositories, null together with the types for every repository the user can read. */
	repositories: string[] | null;
	/** Types whose repositories are all included, also those created later. */
	repositoryTypes: RepositoryType[] | null;
	ownChanges: boolean;
}

export interface MailNotification extends NotificationRequest {
	id: string;
	createdAt: string;
}

export interface NotificationOptions {
	/** The events the permissions of the user allow. */
	events: string[];
	/** The verified address the mails are sent to, null if none is set. */
	email: string | null;
	mailAvailable: boolean;
}

export interface AccountSecurity {
	email: string | null;
	totpEnabled: boolean;
	emailMfaEnabled: boolean;
	recoveryCodesLeft: number;
	/** Whether the server can send mails, email addresses and codes by email need it. */
	mailAvailable: boolean;
}

export interface PasswordResetInfo {
	available: boolean;
	username: string | null;
	totpRequired: boolean;
}

/** A grant of a user or a group, exactly one of both is set. */
export interface Permission {
	repository: string;
	username: string | null;
	group: string | null;
	/** The packages or paths the grant is restricted to, null for the whole repository. */
	pattern: string | null;
	level: AccessLevel;
}

/** The effective access of a user per repository and the grants it comes from. */
export interface UserAccess {
	username: string;
	admin: boolean;
	groups: string[];
	repositories: {
		repository: string;
		type: RepositoryType;
		/** The level on the whole repository, null if the user only has levels restricted to patterns. */
		level: AccessLevel | null;
		publicRead: boolean;
		grants: Permission[];
	}[];
}

/**
 * How a grant restricted to a pattern is matched in a repository of the type, shown next to the pattern field.
 */
export const PATTERN_HINTS: Record<RepositoryType, { subject: string; example: string }> = {
	maven: {subject: 'the path of a file, or a group id with an optional :artifactId', example: 'com.example, com.example:lib-*, com/example/**'},
	generic: {subject: 'the path of a file', example: 'team-a/**, releases/*.zip'},
	pypi: {subject: 'the normalized project name', example: 'acme-*'},
	npm: {subject: 'the package name', example: '@scope/*, acme-*'},
	nuget: {subject: 'the package id, without case', example: 'Acme.*'},
	cargo: {subject: 'the crate name, - and _ are equal', example: 'acme-*'},
	go: {subject: 'the module path, with case', example: 'example.com/team/**'},
	oci: {subject: 'the image name below the repository', example: 'team/*, team/**'},
	debian: {subject: 'the package name', example: 'libacme*'},
};

export const WEBHOOK_EVENTS = ['artifact.published', 'artifact.deleted', 'package.deleted', 'package.promoted', 'package.tagged', 'repository.created', 'repository.deleted', 'integrity.problem', 'vulnerability.found'] as const;
export type WebhookEvent = (typeof WEBHOOK_EVENTS)[number];

export interface Webhook {
	id: string;
	repository: string | null;
	url: string;
	hasSecret: boolean;
	events: string[];
	active: boolean;
	createdAt: string;
	createdBy: string | null;
	/** Only the events with a custom payload or an own path */
	payloads: WebhookPayload[];
}

export interface WebhookPayload {
	event: string;
	/** Appended to the url for this event */
	path?: string | null;
	/** The body with placeholders like {{repository}} in its texts, none for the default one */
	template?: Json;
}

export interface WebhookEventInfo {
	event: string;
	values: WebhookEventValue[];
}

export interface WebhookEventValue {
	name: string;
	description: string;
	standard: boolean;
	/** An example of the value as json */
	sample: string;
}

export interface WebhookDelivery {
	id: string;
	event: string;
	repository: string | null;
	success: boolean;
	statusCode: number;
	error: string | null;
	createdAt: string;
}

export interface AuditEntry {
	id: string;
	timestamp: string;
	actor: string | null;
	action: string;
	repository: string | null;
	target: string | null;
	ip: string | null;
	detail: string | null;
}

export interface Token {
	id: string;
	username: string;
	name: string;
	level: AccessLevel;
	createdAt: string;
	expiresAt: string | null;
	allowedIps: string | null;
	rateLimit: number;
	lastUsedAt: string | null;
	lastUsedIp: string | null;
	token: string | null;
}

export interface PackageDetail extends Downloads {
	name: string;
	versions: PackageVersion[];
	tags: Record<string, string>;
	files: FileEntry[];
	vulnerabilities: VulnerabilitySummary | null;
}

/** A package of the cross repository package list, sorted and paged by the server. */
export interface PackageSummary extends Downloads {
	repository: string;
	type: RepositoryType;
	name: string;
	versions: PackageVersion[];
	tags: Record<string, string>;
	files: number;
	size: number;
	updatedAt: string | null;
	vulnerabilities: VulnerabilitySummary | null;
}

export interface Tree {
	prefix: string;
	folders: string[];
	files: FileEntry[];
}

export interface SearchResult {
	repository: string;
	type: RepositoryType;
	name: string;
}

export interface RepositorySummary {
	name: string;
	type: RepositoryType;
	kind: RepositoryClass;
	description: string | null;
	publicRead: boolean;
	packages: number;
	versions: number;
	files: number;
	size: number;
	lastUpload: string | null;
}

export interface RecentVersion {
	repository: string;
	type: RepositoryType;
	packageName: string;
	version: string;
	createdAt: string;
	createdBy: string | null;
	tags: string[];
}

export interface ActivityBucket {
	/** Start of the hour (UTC) */
	hour: string;
	counts: Partial<Record<RepositoryType, number>>;
}

export interface Summary {
	repositories: RepositorySummary[];
	recent: RecentVersion[];
	activity: ActivityBucket[];
}

export type SettingValue = boolean | number | string | null;

/** A runtime setting of the instance or of a repository with what is needed to edit it. */
export interface Setting {
	key: string;
	group: string;
	label: string;
	description: string;
	type: 'boolean' | 'number' | 'choice' | 'text';
	/** The unit of a number, e.g. bytes or minutes, empty for a plain number. */
	unit: string | null;
	min: number | null;
	max: number | null;
	choices: string[] | null;
	maxLength: number | null;
	defaultValue: SettingValue;
	value: SettingValue;
	/** Whether the value was changed from the default. */
	changed: boolean;
	updatedAt: string | null;
	updatedBy: string | null;
}

export interface JobRun {
	startedAt: string;
	finishedAt: string;
	success: boolean;
	summary: string | null;
	error: string | null;
	/** schedule or the name of the administrator that started the run. */
	trigger: string;
}

export interface Job {
	name: string;
	label: string;
	description: string;
	enabled: boolean;
	intervalMinutes: number;
	/** The instance settings that enable the job and hold its interval. */
	enabledSetting: string;
	intervalSetting: string;
	/** Whether the job is enabled and configured per repository in the repository settings. */
	perRepository: boolean;
	runningSince: string | null;
	nextRunAt: string | null;
	lastRun: JobRun | null;
	/** The repositories a job per repository is switched on for, whether it runs for the instance or not, empty for any other job. */
	repositories: JobRepository[];
}

export interface JobRepository {
	name: string;
	type: RepositoryType;
	/** Whether the job only reports what it would delete in the repository, null for a job without a dry run. */
	dryRun: boolean | null;
}

/** How much of the stored content the integrity check covers, the files are counted by their content. */
export interface IntegrityCoverage {
	repositories: number;
	files: number;
	/** The files verified within the reverify interval. */
	checked: number;
	/** The open problems of all repositories. */
	problems: number;
	reverifyDays: number;
}

export type BackupKind = 'full' | 'repositories';
export type BackupStatus = 'queued' | 'running' | 'completed' | 'failed';

export interface BackupOptions {
	includeAudit: boolean;
	includeStatistics: boolean;
	includeCache: boolean;
	includeGrants: boolean;
}

/** The manifest of an archive, what it holds and which server wrote it. */
export interface BackupManifest {
	format: number;
	serverVersion: string;
	schemaVersion: string;
	createdAt: string;
	createdBy: string | null;
	kind: BackupKind;
	repositories: { name: string; type: RepositoryType; kind: RepositoryClass; members: string[] }[];
	options: BackupOptions;
	/** The number of rows per table. */
	tables: Record<string, number>;
	blobs: number;
	blobBytes: number;
	secrets: string[];
	/** The users and groups the grants of the archive name, `user:<name>` or `group:<name>`. */
	grantSubjects?: string[];
}

export interface ImportReport {
	status: BackupStatus;
	mode: BackupKind;
	conflict: 'skip' | 'rename' | 'replace' | null;
	startedAt: string;
	startedBy: string;
	finishedAt: string | null;
	repositories: { name: string; target: string | null; action: 'created' | 'replaced' | 'renamed' | 'skipped'; reason: string | null }[];
	rows: Record<string, number>;
	blobs: number;
	blobsPresent: number;
	warnings: string[];
	error: string | null;
}

/** An archive of the backup directory: an export, a scheduled backup or an upload. */
export interface Backup {
	id: string;
	origin: 'export' | 'schedule' | 'upload';
	status: BackupStatus;
	fileName: string;
	createdAt: string;
	createdBy: string | null;
	finishedAt: string | null;
	size: number;
	encrypted: boolean;
	/** Null for an encrypted upload that was not inspected with its passphrase yet. */
	kind: BackupKind | null;
	repositories: string[];
	options: BackupOptions | null;
	manifest: BackupManifest | null;
	error: string | null;
	warnings: string[];
	/** The progress of the running export or import in bytes, total is 0 while it is unknown. */
	progress: { phase: string; done: number; total: number } | null;
	lastImport: ImportReport | null;
	lastVerify: BackupVerification | null;
}

/** The last verification of an archive, which reads it whole without importing it. */
export interface BackupVerification {
	status: BackupStatus;
	startedAt: string;
	startedBy: string;
	finishedAt: string | null;
	blobs: number;
	rows: number;
	error: string | null;
}

/** The size of the blobs an export would write and the free space of the backup directory. */
export interface BackupEstimate {
	blobs: number;
	blobBytes: number;
	freeBytes: number;
}

/** The result of repairing every listed integrity problem. */
export interface IntegrityBulkRepair {
	repaired: number;
	damaged: number;
	skipped: number;
	failed: number;
	remaining: number;
}

/** A typed passphrase or the passphrase of the server, ARTIFACTORY_BACKUP_PASSPHRASE. */
export interface PassphraseChoice {
	passphrase?: string;
	useServerPassphrase?: boolean;
}

export interface BackupList {
	directory: string;
	scheduledEncrypted: boolean;
	archives: Backup[];
}

/** One page of a list the server sorts and pages, total is the number of all matching rows. */
export interface Page<T> {
	rows: T[];
	total: number;
}

/** A README or LICENSE of a package version, extracted from its files by the server. */
export interface PackageDocument {
	/** The file name it was read from, e.g. README.md */
	name: string;
	/** markdown is rendered, everything else is shown as it is */
	format: 'markdown' | 'text';
	content: string;
	/** Whether the file was longer than the limit of the server and was cut off. */
	truncated: boolean;
}

export interface Documents {
	readme: PackageDocument | null;
	license: PackageDocument | null;
}

/** The result of the verification of a signature against the trusted keys of a repository. */
export type SignatureStatus = 'valid' | 'invalid' | 'unknown-key' | 'unsigned' | 'unverified';

export interface Signature {
	/** openpgp, cosign or notation */
	format: string;
	status: SignatureStatus;
	keyFingerprint: string | null;
	signer: string | null;
	detail: string | null;
	/** The .asc file or the digest of the signature manifest */
	reference: string | null;
}

export interface FileSignature {
	/** The path of the file, the digest of an OCI manifest */
	path: string;
	/** null while the repository does not verify signatures */
	check: { status: SignatureStatus; signatures: Signature[]; checkedAt: string } | null;
	/** Whether the server serves a signature of its own, because the file was uploaded without one */
	serverSigned: boolean;
}

export interface Signatures {
	policy: 'off' | 'verify' | 'require';
	signs: boolean;
	files: FileSignature[];
}

export interface TrustedKey {
	fingerprint: string;
	/** openpgp, cosign or x509 */
	kind: string;
	userIds: string[];
	expiresAt: string | null;
	expired: boolean;
	addedAt: string;
	addedBy: string | null;
	key: string;
}

export interface SigningKey {
	purpose: string;
	fingerprint: string;
	signingFingerprint: string;
	userIds: string[];
	createdAt: string;
	/** The path below the repository the public key is served at */
	path: string;
	publicKey: string;
}

export interface PromoteResult {
	source: string;
	target: string;
	mode: 'copy' | 'move';
	packageName: string | null;
	versions: string[];
	path: string | null;
	targetPath: string | null;
	files: number;
	/** Whether the target changed, false if it already had the identical files. */
	changed: boolean;
}

export interface UploadResult {
	repository: string;
	packageName: string | null;
	version: string | null;
	paths: string[];
	/** Whether something was stored, false if the identical files were already stored. */
	created: boolean;
}

/** The hint of the mutable tag patterns of an OCI repository. */
export const MUTABLE_TAGS_HINT = 'Comma separated tags that can be pushed again although redeploys are off, * matches any characters and ? one character, e.g. latest, nightly, *-dev';

/** Splits the comma or whitespace separated mutable tag patterns of an input. */
export function parseTagPatterns(text: string): string[] {
	return [...new Set(text.split(/[\s,]+/).map(pattern => pattern.trim()).filter(pattern => pattern.length > 0))];
}

export type StorageLocationType = 'local' | 'sftp';

/** Draining belongs to migrations, a location is draining while its blobs are moved away. */
export type StorageLocationState = 'active' | 'read_only' | 'draining';

/** The configuration of a storage location, secrets are write only and only reported as configured. */
export interface StorageLocationConfig {
	path: string | null;
	/** The directory a local location uses, its path or ARTIFACTORY_STORAGE_PATH. */
	effectivePath: string | null;
	followsStoragePath: boolean | null;
	host: string | null;
	port: number | null;
	username: string | null;
	baseDirectory: string | null;
	privateKeyPath: string | null;
	privateKeyConfigured: boolean | null;
	passphraseConfigured: boolean | null;
	passwordConfigured: boolean | null;
	hostKeyFingerprint: string | null;
	/** Set when the stored configuration can not be read. */
	error: string | null;
}

/**
 * The marker file .lartifactory-location in the root of a location holds its id, it protects against two locations pointing to the same place
 * and against unmounted shares. Missing means the location holds blobs but has no marker, foreign that it holds the marker of another location.
 */
export type StorageMarkerState = 'verified' | 'missing' | 'foreign' | 'unreachable';

export interface StorageTest {
	success: boolean;
	message: string;
	testedAt: string;
	durationMillis: number;
}

/** The full sweep of a location, which lists it one prefix directory at a time to find stray copies, missing blobs and leftover temporary files. */
export interface StorageSweep {
	/** Started by hand, waits for the next run of the job storage-sweep. */
	requested: boolean;
	/** A sweep is in progress, it continues with every run of the job. */
	running: boolean;
	sweptPrefixes: number;
	totalPrefixes: number;
	startedAt: string | null;
	finishedAt: string | null;
	/** The counts of the sweep in progress or of the last sweep. */
	deletedBlobs: number;
	missingBlobs: number;
	deletedParts: number;
}

export interface StorageLocation {
	id: string;
	name: string;
	type: StorageLocationType;
	state: StorageLocationState;
	writeTarget: boolean;
	config: StorageLocationConfig;
	blobCount: number;
	usedBytes: number;
	/** Free and total space, null when the backend can not tell. */
	freeBytes: number | null;
	totalBytes: number | null;
	lastTest: StorageTest | null;
	/** The last check of the marker file in the root of the location, null if not checked yet. */
	markerState: StorageMarkerState | null;
	markerMessage: string | null;
	/** The id of the queued, running or paused migration of the location. */
	activeMigration: string | null;
	/** The full sweep of the location, null if it was never swept or requested. */
	fullSweep: StorageSweep | null;
	createdAt: string;
	createdBy: string | null;
}

/** A location to create or the changes of one, omitted fields are kept and an empty secret keeps the stored one. */
export interface StorageLocationRequest {
	name?: string;
	type?: StorageLocationType;
	state?: 'active' | 'read_only';
	path?: string;
	host?: string;
	port?: number;
	username?: string;
	baseDirectory?: string;
	privateKeyPath?: string;
	privateKey?: string;
	passphrase?: string;
	password?: string;
	clearPassword?: boolean;
	clearPrivateKey?: boolean;
	hostKeyFingerprint?: string;
}

export interface HostKey {
	host: string;
	port: number;
	type: string;
	fingerprint: string;
}

export type StorageMigrationState = 'queued' | 'running' | 'paused' | 'completed' | 'failed' | 'cancelled';

/** The states of a migration that has not ended yet. */
export const OPEN_MIGRATION_STATES: StorageMigrationState[] = ['queued', 'running', 'paused'];

export interface StorageMigration {
	id: string;
	source: string;
	sourceName: string;
	target: string;
	targetName: string;
	state: StorageMigrationState;
	totalBlobs: number;
	totalBytes: number;
	movedBlobs: number;
	movedBytes: number;
	failedBlobs: number;
	lastError: string | null;
	verify: boolean;
	createdBy: string | null;
	createdAt: string;
	startedAt: string | null;
	finishedAt: string | null;
	/** Only known while the migration runs. */
	bytesPerSecond: number | null;
	etaSeconds: number | null;
}

export interface TemporaryFiles {
	path: string;
	files: number;
	bytes: number;
	oldest: string | null;
	/** Files in use, e.g. by open OCI upload sessions, they are never cleared. */
	retained: number;
	/** The default and lowest minimum age of cleared files, the setting storage.temp.clear-min-age. */
	clearMinAgeMinutes: number;
}

export interface TemporaryFilesCleared {
	deletedFiles: number;
	deletedBytes: number;
	skippedFiles: number;
	minAgeMinutes: number;
}

export const SEVERITIES = ['critical', 'high', 'medium', 'low', 'unknown'] as const;
export type Severity = (typeof SEVERITIES)[number];

/** The open vulnerabilities of a version or of the versions of a package by severity. */
export interface VulnerabilitySummary {
	critical: number;
	high: number;
	medium: number;
	low: number;
	unknown: number;
	total: number;
	/** The highest severity, null without vulnerabilities. */
	highest: Severity | null;
	scannedAt: string;
}

/** A vulnerability OSV.dev reports for a package version. */
export interface VulnerabilityFinding {
	repository: string;
	type: RepositoryType;
	packageName: string;
	version: string;
	/** The OSV id, its page is https://osv.dev/vulnerability/{id} */
	id: string;
	/** Other ids, e.g. the CVE */
	aliases: string[];
	summary: string;
	severity: Severity;
	score: number | null;
	vector: string | null;
	affected: string;
	fixed: string[];
	/** Only in the findings of one version */
	references: { type: string; url: string }[];
	firstSeenAt: string;
	lastSeenAt: string;
	/** When OSV stopped reporting it, null while it is reported */
	resolvedAt: string | null;
	/** The packages in the version that are affected, null if the version itself is */
	component: string | null;
}

export interface VersionVulnerabilities {
	/** Whether the version is scanned, false while the scan is disabled for the repository or the type has no OSV ecosystem */
	scanned: boolean;
	scannedAt: string | null;
	ecosystem: string | null;
	minSeverity: string;
	findings: VulnerabilityFinding[];
}

export type IntegrityKind = 'missing' | 'unreadable' | 'size' | 'digest';

/** A file whose stored content does not match its record. */
export interface IntegrityProblem {
	repository: string;
	path: string;
	kind: IntegrityKind;
	sha256: string;
	expectedSize: number;
	actualSize: number | null;
	actualSha256: string | null;
	detectedAt: string;
	checkedAt: string;
	/** Whether it is a cached file of a remote repository that can be fetched from the upstream again */
	refetchable: boolean;
}

/** The types the vulnerability scan covers, generic files have no package identity. */
export const SCANNED_TYPES: RepositoryType[] = ['maven', 'pypi', 'npm', 'nuget', 'cargo', 'go', 'debian', 'oci'];
