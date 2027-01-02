import {type AccessLevel, type AccountSecurity, type AuditEntry, type Backup, type BackupKind, type BackupEstimate, type BackupList, type IntegrityBulkRepair, type IntegrityCoverage, type PassphraseChoice, type Documents, type FileEntry, type Group, type Health, type HostKey, type IntegrityKind, type IntegrityProblem, type Job, type MfaChallenge, type MailNotification, type MfaMethod, type NotificationOptions, type NotificationRequest, type Package, type PackageDetail, type PackageSummary, type Page, type PasswordResetInfo, type Permission, type Principal, type PromoteResult, type Repository, type SearchResult, type Setting, type SettingValue, type Signatures, type SigningKey, sortRepositories, type StorageLocation, type StorageLocationRequest, type StorageMigration, type StorageTest, type Summary, type TemporaryFiles, type TemporaryFilesCleared, type Token, type Tree, type TrustedKey, type UploadResult, type User, type UserAccess, type VersionVulnerabilities, type VulnerabilityFinding, type Webhook, type WebhookDelivery, type WebhookEventInfo, type WebhookPayload} from './types';

/** Only a hint that a session cookie was set, the session itself is an HttpOnly cookie that no script can read. */
const SIGNED_IN_KEY = 'lartifactory.signedIn';
/** The key the session token was stored under before it moved into a cookie. */
const LEGACY_STORAGE_KEY = 'lartifactory.auth';

interface CreatedSession {
	username: string;
	expiresAt: string;
}

export class ApiError extends Error {
	constructor(readonly status: number, message: string) {
		super(message);
	}
}

let signedIn = readSignedIn();
/** Counts the sign ins, caches keyed by it never hand data loaded for one session to another. */
let generation = 0;
let unauthorizedListener: (() => void) | null = null;

revokeLegacySession();

function readSignedIn(): boolean {
	try {
		return sessionStorage.getItem(SIGNED_IN_KEY) !== null || localStorage.getItem(SIGNED_IN_KEY) !== null;
	} catch {
		return false;
	}
}

/**
 * A session token stored by an earlier version is revoked and removed, a script could read it from the storage.
 */
function revokeLegacySession(): void {
	try {
		const legacy = sessionStorage.getItem(LEGACY_STORAGE_KEY) ?? localStorage.getItem(LEGACY_STORAGE_KEY);
		sessionStorage.removeItem(LEGACY_STORAGE_KEY);
		localStorage.removeItem(LEGACY_STORAGE_KEY);
		if (legacy?.startsWith('Bearer las_')) {
			fetch('/api/session', {method: 'DELETE', headers: {'X-Requested-With': 'XMLHttpRequest', Authorization: legacy}}).catch(() => undefined);
		}
	} catch {
		// Storage unavailable, nothing was stored
	}
}

export function basicAuthorization(username: string, secret: string): string {
	const bytes = new TextEncoder().encode(`${username}:${secret}`);
	return 'Basic ' + btoa(String.fromCharCode(...bytes));
}

/** Records whether the browser holds a session cookie, remember keeps the hint across browser restarts like the cookie itself. */
export function setSignedIn(value: boolean, remember = false): void {
	signedIn = value;
	if (value) {
		generation++;
	}
	try {
		sessionStorage.removeItem(SIGNED_IN_KEY);
		localStorage.removeItem(SIGNED_IN_KEY);
		if (value) {
			(remember ? localStorage : sessionStorage).setItem(SIGNED_IN_KEY, 'true');
		}
	} catch {
		// Storage is unavailable (private mode), the hint only lives in memory
	}
}

/** Identifies the current session without revealing it, caches use it to never hand data loaded for one user to another. */
export function currentAuthorization(): string | null {
	return signedIn ? `session-${generation}` : null;
}

/** Whether the browser is signed in with a session, the ui only ever signs in with sessions, never stores passwords or tokens. */
export function hasSession(): boolean {
	return signedIn;
}

export function onUnauthorized(listener: () => void): void {
	unauthorizedListener = listener;
}

function headers(extra?: Record<string, string>): Record<string, string> {
	// X-Requested-With prevents the server from sending a WWW-Authenticate challenge, which would open the browser login dialog
	// It also proves to the server that the request comes from the web ui, the session cookie is only accepted together with it
	return {'X-Requested-With': 'XMLHttpRequest', ...extra};
}

async function errorMessage(response: Response): Promise<string> {
	const text = await response.text().catch(() => '');
	if (!text) {
		return `${response.status} ${response.statusText}`;
	}
	try {
		// Errors of the management api are an ErrorResponse, the package protocols answer plain text
		const json = JSON.parse(text);
		if (json && typeof json.error === 'string') {
			return json.description ? `${json.error}: ${json.description}` : json.error;
		}
	} catch {
		// Plain text error
	}
	return text;
}

async function send(method: string, path: string, body?: unknown, silent = false, extraHeaders?: Record<string, string>): Promise<Response> {
	const response = await fetch(path, {
		method,
		headers: {...headers(body === undefined ? undefined : {'Content-Type': 'application/json'}), ...extraHeaders},
		body: body === undefined ? undefined : JSON.stringify(body),
	});
	if (!response.ok) {
		if (response.status === 401 && !silent && signedIn && unauthorizedListener) {
			unauthorizedListener();
		}
		throw new ApiError(response.status, await errorMessage(response));
	}
	return response;
}

async function parse<T>(response: Response): Promise<T> {
	if (response.status === 204) {
		return undefined as T;
	}
	const text = await response.text();
	return (text ? JSON.parse(text) : undefined) as T;
}

async function request<T>(method: string, path: string, body?: unknown, silent = false): Promise<T> {
	return parse<T>(await send(method, path, body, silent));
}

/**
 * Loads one page of a paged list endpoint, the server reports the number of all matching rows in X-Total-Count.
 */
async function requestPage<T>(path: string, params: Record<string, string | number | boolean | undefined>): Promise<Page<T>> {
	const response = await send('GET', `${path}${query(Object.fromEntries(Object.entries(params).map(([key, value]) => [key, value?.toString()])))}`);
	const rows = await parse<T[]>(response);
	return {rows, total: Number(response.headers.get('X-Total-Count') ?? rows.length)};
}

/** Sorting and paging of a server side list. */
export interface PageRequest {
	offset: number;
	limit: number;
	sort?: string;
	dir?: 'asc' | 'desc';
}

function query(params: Record<string, string | undefined>): string {
	const search = new URLSearchParams();
	for (const [key, value] of Object.entries(params)) {
		if (value !== undefined && value !== '') {
			search.set(key, value);
		}
	}
	const result = search.toString();
	return result ? `?${result}` : '';
}

const enc = encodeURIComponent;
/** The path of a repository in the management api, its reference type/name. */
const refPath = (reference: string) => reference.split('/').map(enc).join('/');

export const api = {
	health: () => request<Health>('GET', '/health'),
	// Silent: a failed sign in must not be reported as an expired session
	me: () => request<Principal>('GET', '/api/me', undefined, true),
	// Signs in with the password or an access token once, the server sets the session as an HttpOnly cookie. A session created from a token
	// is restricted to the level of the token and ends when the token is revoked, so the token itself never reaches browser storage.
	// A user with two-factor authentication gets a challenge instead of a session, completeMfa answers it with a code
	createSession: async (username: string, secret: string, remember: boolean) =>
		parse<CreatedSession | MfaChallenge>(await send('POST', '/api/session', {remember}, true, {Authorization: basicAuthorization(username, secret)})),
	completeMfa: (challenge: string, method: MfaMethod, code: string) => request<CreatedSession>('POST', '/api/session/mfa', {challenge, method, code}, true),
	sendMfaEmail: (challenge: string) => request<void>('POST', '/api/session/mfa/email', {challenge}, true),
	
	accountSecurity: () => request<AccountSecurity>('GET', '/api/account/security'),
	requestEmailChange: (email: string, password: string, code?: string) => request<void>('POST', '/api/account/email', {email, password, code}),
	verifyEmail: (code: string) => request<AccountSecurity>('POST', '/api/account/email/verify', {code}),
	removeEmail: (password: string, code?: string) => request<AccountSecurity>('POST', '/api/account/email/remove', {password, code}),
	setupTotp: (password: string, code?: string) => request<{ secret: string; uri: string }>('POST', '/api/account/mfa/totp/setup', {password, code}),
	enableTotp: (code: string) => request<{ recoveryCodes: string[] | null }>('POST', '/api/account/mfa/totp/enable', {code}),
	enableEmailMfa: (password: string, code?: string) => request<{ recoveryCodes: string[] | null }>('POST', '/api/account/mfa/email/enable', {password, code}),
	sendConfirmationCode: () => request<void>('POST', '/api/account/mfa/email/code'),
	disableMfa: (method: 'totp' | 'email', password: string, code?: string) => request<AccountSecurity>('POST', `/api/account/mfa/${method}/disable`, {password, code}),
	regenerateRecoveryCodes: (password: string, code?: string) => request<{ recoveryCodes: string[] }>('POST', '/api/account/mfa/recovery-codes', {password, code}),
	
	passwordResetAvailable: () => request<PasswordResetInfo>('GET', '/api/password-reset', undefined, true),
	requestPasswordReset: (login: string) => request<void>('POST', '/api/password-reset', {login}, true),
	checkPasswordReset: (token: string) => request<PasswordResetInfo>('POST', '/api/password-reset/check', {token}, true),
	completePasswordReset: (token: string, password: string, code: string | undefined, revokeTokens: boolean) => request<void>('POST', '/api/password-reset/complete', {token, password, code, revokeTokens}, true),
	deleteSession: () => request<void>('DELETE', '/api/session', undefined, true),
	
	// Sorted by type in the order of REPOSITORY_TYPES, then by name, so every page lists them the same way
	repositories: () => request<Repository[]>('GET', '/api/repositories').then(sortRepositories),
	repository: (repository: string) => request<Repository>('GET', `/api/repositories/${refPath(repository)}`),
	createRepository: (body: {
		name: string;
		type: string;
		description?: string;
		publicRead: boolean;
		allowRedeploy: boolean;
		mutableTags?: string[];
		remote?: { url: string; cacheEnabled: boolean; username?: string; password?: string; upstreamKey?: string };
		members?: string[];
	}) => request<Repository>('POST', '/api/repositories', body),
	updateRepository: (repository: string, body: {
		description?: string;
		publicRead?: boolean;
		allowRedeploy?: boolean;
		mutableTags?: string[];
		remote?: { url: string; cacheEnabled: boolean; username?: string; password?: string; upstreamKey?: string };
		members?: string[];
	}) => request<Repository>('PATCH', `/api/repositories/${refPath(repository)}`, body),
	deleteRepository: (repository: string) => request<void>('DELETE', `/api/repositories/${refPath(repository)}`),
	repositorySettings: (repository: string) => request<Setting[]>('GET', `/api/repositories/${refPath(repository)}/settings`),
	// A null value resets a setting to its default, e.g. removes the storage quota
	updateRepositorySettings: (repository: string, changes: Record<string, SettingValue>) => request<Setting[]>('PATCH', `/api/repositories/${refPath(repository)}/settings`, changes),
	packages: (repository: string, page: PageRequest, q?: string) => requestPage<Package>(`/api/repositories/${refPath(repository)}/packages`, {q, offset: page.offset, limit: page.limit}),
	pkg: (repository: string, pkg: string) => request<PackageDetail>('GET', `/api/repositories/${refPath(repository)}/packages/${enc(pkg)}`),
	tree: (repository: string, prefix: string) => request<Tree>('GET', `/api/repositories/${refPath(repository)}/tree${query({prefix})}`),
	deletePackage: (repository: string, pkg: string, version?: string) =>
		request<void>('DELETE', `/api/repositories/${refPath(repository)}/packages${query({package: pkg, version})}`),
		// The README and LICENSE of a version, or of a folder of a generic repository
		documents: (repository: string, target: { packageName: string; version: string } | { path: string }) => request<Documents>('GET', `/api/repositories/${refPath(repository)}/documents${query('path' in target
			? {path: target.path}
			: {package: target.packageName, version: target.version})}`),
		// The signature status of the files of a version, verified against the trusted keys of the repository
		signatures: (repository: string, packageName: string, version: string) => request<Signatures>('GET', `/api/repositories/${refPath(repository)}/signatures${query({package: packageName, version})}`),
		// The public key the server signs the Debian indexes or the Maven artifacts of the repository with, 404 if it signs nothing
		signingKey: (repository: string) => request<SigningKey>('GET', `/api/repositories/${refPath(repository)}/signing-key`),
		trustedKeys: (repository: string) => request<TrustedKey[]>('GET', `/api/repositories/${refPath(repository)}/trusted-keys`),
		addTrustedKeys: (repository: string, key: string) => request<TrustedKey[]>('POST', `/api/repositories/${refPath(repository)}/trusted-keys`, {key}),
		removeTrustedKey: (repository: string, fingerprint: string) => request<void>('DELETE', `/api/repositories/${refPath(repository)}/trusted-keys/${enc(fingerprint)}`),
		// Copies or moves versions (or a path of a generic repository) into a local repository of the same type
		promote: (repository: string, body: {
			target: string;
			mode: 'copy' | 'move';
			packageName?: string;
			versions?: string[];
			path?: string;
			targetPath?: string;
			distribution?: string;
			component?: string;
		}) => request<PromoteResult>('POST', `/api/repositories/${refPath(repository)}/promote`, body),
		// The vulnerabilities of a version, a virtual repository answers with those of its members
		versionVulnerabilities: (repository: string, packageName: string, version: string) => request<VersionVulnerabilities>('GET', `/api/repositories/${refPath(repository)}/vulnerabilities${query({package: packageName, version})}`),
		scanVulnerabilities: (repository: string, packageName: string, version: string) => request<VersionVulnerabilities>('POST', `/api/repositories/${refPath(repository)}/vulnerabilities/scan`, {packageName, version}),
		// The files the integrity check found damaged, administrators only
		integrityProblems: (filter: { repository?: string; kind?: IntegrityKind; path?: string }, page: { offset: number; limit: number }) => requestPage<IntegrityProblem>(filter.repository
			? `/api/repositories/${refPath(filter.repository)}/integrity` : '/api/integrity', {kind: filter.kind, path: filter.path, ...page}),
		// Verifies or fetches again at most 100 listed problems per call, remaining tells whether to call it again
		repairAllIntegrity: (filter: { repository?: string; kind?: IntegrityKind; path?: string }, action: 'verify' | 'refetch') =>
			request<IntegrityBulkRepair>('POST', `/api/integrity/repair${query({repository: filter.repository, kind: filter.kind, path: filter.path})}`, {action}),
		integrityCoverage: () => request<IntegrityCoverage>('GET', '/api/integrity/coverage'),
		repairIntegrity: (repository: string, path: string, action: 'verify' | 'refetch' | 'delete') => request<{ problem: IntegrityProblem | null }>('POST', `/api/repositories/${refPath(repository)}/integrity/repair`, {path, action}),
	vulnerabilities: (filter: { repository?: string; type?: string; severity?: string; state?: string; q?: string; latest?: boolean }, page: { offset: number; limit: number }) =>
		requestPage<VulnerabilityFinding>('/api/vulnerabilities', {...filter, ...page}),
	summary: (repository?: string) => request<Summary>('GET', `/api/summary${query({repository})}`),
	allPackages: (filter: { type?: string; repository?: string; q?: string }, page: PageRequest) => requestPage<PackageSummary>('/api/packages', {...filter, ...page}),
	allFiles: (filter: { type?: string; repository?: string; q?: string }, page: PageRequest) => requestPage<FileEntry>('/api/files', {...filter, ...page}),
	search: (q: string, limit = 8) => request<SearchResult[]>('GET', `/api/search${query({q, limit: String(limit)})}`),
	
	users: () => request<User[]>('GET', '/api/users'),
	createUser: (body: { username: string; password: string; admin: boolean }) => request<User>('POST', '/api/users', body),
	updateUser: (username: string, body: { password?: string; currentPassword?: string; admin?: boolean; revokeTokens?: boolean }) => request<User>('PATCH', `/api/users/${enc(username)}`, body),
	deleteUser: (username: string) => request<void>('DELETE', `/api/users/${enc(username)}`),
	resetUserMfa: (username: string) => request<void>('DELETE', `/api/users/${enc(username)}/mfa`),
	userAccess: (username: string) => request<UserAccess>('GET', `/api/users/${enc(username)}/access`),
	
	groups: () => request<Group[]>('GET', '/api/groups'),
	createGroup: (body: { name: string; description?: string; members?: string[] }) => request<Group>('POST', '/api/groups', body),
	// An empty description removes it, a new name moves the members and permissions of the group
	updateGroup: (name: string, body: { name?: string; description?: string }) => request<Group>('PATCH', `/api/groups/${enc(name)}`, body),
	deleteGroup: (name: string) => request<void>('DELETE', `/api/groups/${enc(name)}`),
	addGroupMember: (name: string, username: string) => request<Group>('PUT', `/api/groups/${enc(name)}/members/${enc(username)}`),
	removeGroupMember: (name: string, username: string) => request<Group>('DELETE', `/api/groups/${enc(name)}/members/${enc(username)}`),
	
	permissions: (filter: { repository?: string; username?: string; group?: string } = {}) => request<Permission[]>('GET', `/api/permissions${query(filter)}`),
	// Exactly one of username and group, a pattern restricts the grant to the matching packages or paths
	setPermission: (body: { repository: string; username?: string; group?: string; pattern?: string; level: AccessLevel }) => request<Permission>('PUT', '/api/permissions', body),
	deletePermission: (permission: Pick<Permission, 'repository' | 'username' | 'group' | 'pattern'>) => request<void>('DELETE', `/api/permissions${query({
		repository: permission.repository,
		username: permission.username ?? undefined,
		group: permission.group ?? undefined,
		pattern: permission.pattern ?? undefined,
	})}`),
	
	tokens: (username?: string) => request<Token[]>('GET', `/api/tokens${query({username})}`),
	createToken: (body: { name: string; username?: string; level: AccessLevel; expiresInDays?: number; allowedIps?: string; rateLimitPerMinute?: number }) => request<Token>('POST', '/api/tokens', body),
	deleteToken: (id: string) => request<void>('DELETE', `/api/tokens/${enc(id)}`),
	
	audit: (filter: { repository?: string; actor?: string; action?: string; from?: string; to?: string }, page: { offset: number; limit: number }) =>
		requestPage<AuditEntry>('/api/audit', {...filter, ...page}),
	
	notifications: () => request<MailNotification[]>('GET', '/api/notifications'),
	notificationOptions: () => request<NotificationOptions>('GET', '/api/notifications/options'),
	createNotification: (body: NotificationRequest) => request<MailNotification>('POST', '/api/notifications', body),
	replaceNotification: (id: string, body: NotificationRequest) => request<MailNotification>('PUT', `/api/notifications/${enc(id)}`, body),
	setNotificationActive: (id: string, active: boolean) => request<MailNotification>('PATCH', `/api/notifications/${enc(id)}`, {active}),
	deleteNotification: (id: string) => request<void>('DELETE', `/api/notifications/${enc(id)}`),
	testNotification: (id: string) => request<void>('POST', `/api/notifications/${enc(id)}/test`),
	
	webhooks: (repository?: string) => request<Webhook[]>('GET', `/api/webhooks${query({repository})}`),
	createWebhook: (body: { repository?: string; url: string; secret?: string; events: string[]; active: boolean; payloads?: WebhookPayload[] }) => request<Webhook>('POST', '/api/webhooks', body),
	updateWebhook: (id: string, body: { url?: string; events?: string[]; active?: boolean; repository?: string; secret?: string; payloads?: WebhookPayload[] }) => request<Webhook>('PATCH', `/api/webhooks/${enc(id)}`, body),
	deleteWebhook: (id: string) => request<void>('DELETE', `/api/webhooks/${enc(id)}`),
	// Without an event a ping is sent, otherwise the event with sample values
	testWebhook: (id: string, event?: string) => request<WebhookDelivery>('POST', `/api/webhooks/${enc(id)}/test${query({event})}`),
	webhookEvents: () => request<WebhookEventInfo[]>('GET', '/api/webhooks/events'),
	webhookDeliveries: (id: string) => request<WebhookDelivery[]>('GET', `/api/webhooks/${enc(id)}/deliveries`),
	
	settings: () => request<Setting[]>('GET', '/api/settings'),
	// A null value resets a setting to its default
	updateSettings: (changes: Record<string, SettingValue>) => request<Setting[]>('PATCH', '/api/settings', changes),
	jobs: () => request<Job[]>('GET', '/api/jobs'),
	runJob: (name: string) => request<Job>('POST', `/api/jobs/${enc(name)}/run`),
	storageLocations: () => request<StorageLocation[]>('GET', '/api/storage/locations'),
	createStorageLocation: (body: StorageLocationRequest) => request<StorageLocation>('POST', '/api/storage/locations', body),
	updateStorageLocation: (id: string, body: StorageLocationRequest) => request<StorageLocation>('PATCH', `/api/storage/locations/${enc(id)}`, body),
	// Only an empty location that is not the write target can be deleted
	deleteStorageLocation: (id: string) => request<void>('DELETE', `/api/storage/locations/${enc(id)}`),
	// A failed test is answered with success false, not an error status
	testStorageLocation: (id: string) => request<StorageTest>('POST', `/api/storage/locations/${enc(id)}/test`),
	setWriteTarget: (id: string) => request<StorageLocation>('POST', `/api/storage/locations/${enc(id)}/write-target`),
	sweepStorageLocation: (id: string) => request<StorageLocation>('POST', `/api/storage/locations/${enc(id)}/sweep`),
	// Connects to the server and reports its host key, so an administrator can confirm the fingerprint before it is pinned
	hostKey: (host: string, port?: number) => request<HostKey>('POST', '/api/storage/locations/host-key', {host, port}),
	storageMigrations: () => request<StorageMigration[]>('GET', '/api/storage/migrations'),
	startStorageMigration: (body: { source: string; target: string; verify: boolean }) => request<StorageMigration>('POST', '/api/storage/migrations', body),
	controlStorageMigration: (id: string, action: 'pause' | 'resume' | 'cancel') => request<StorageMigration>('POST', `/api/storage/migrations/${enc(id)}/${action}`),
	temporaryFiles: () => request<TemporaryFiles>('GET', '/api/storage/temp'),
	// At most a year (525600 minutes)
	clearTemporaryFiles: (minAgeMinutes: number) => request<TemporaryFilesCleared>('POST', `/api/storage/temp/clear${query({minAgeMinutes: String(minAgeMinutes)})}`),
	
	// Backups are written and imported in the background, the list reports their progress
	backups: () => request<BackupList>('GET', '/api/backups'),
	createBackup: (body: { kind: BackupKind; repositories?: string[]; includeAudit: boolean; includeStatistics: boolean; includeCache: boolean; includeGrants: boolean; confirmUnencrypted?: boolean } & PassphraseChoice) =>
		request<Backup>('POST', '/api/backups', body),
	estimateBackup: (body: { kind: BackupKind; repositories?: string[]; includeCache: boolean }) => request<BackupEstimate>('POST', '/api/backups/estimate', body, true),
	verifyBackup: (id: string, passphrase: PassphraseChoice) => request<Backup>('POST', `/api/backups/${enc(id)}/verify`, passphrase),
	deleteBackup: (id: string) => request<void>('DELETE', `/api/backups/${enc(id)}`),
	inspectBackup: (id: string, passphrase: PassphraseChoice) => request<Backup>('POST', `/api/backups/${enc(id)}/inspect`, passphrase),
	importBackup: (id: string, body: { mode: BackupKind; repositories?: string[]; conflict?: 'skip' | 'rename' | 'replace'; includeGrants?: boolean; grantSubjects?: string[]; confirm?: boolean } & PassphraseChoice) =>
		request<Backup>('POST', `/api/backups/${enc(id)}/import`, body),
};

/**
 * Downloads an archive of the backup directory with a single use ticket, so the browser streams it to disk.
 */
export async function downloadBackup(backup: Backup): Promise<void> {
	const path = `/api/backups/${enc(backup.id)}/download`;
	const {url} = await request<{ url: string }>('POST', '/api/downloads', {path});
	const link = document.createElement('a');
	link.href = url;
	link.download = backup.fileName;
	document.body.appendChild(link);
	link.click();
	link.remove();
}

/**
 * Uploads an archive into the backup directory as the raw body, XMLHttpRequest reports the progress of the upload.
 */
export function uploadBackup(file: File, onProgress?: (fraction: number) => void): Promise<Backup> {
	return new Promise((resolve, reject) => {
		const xhr = new XMLHttpRequest();
		xhr.open('POST', '/api/backups/upload');
		for (const [name, value] of Object.entries(headers({'Content-Type': 'application/octet-stream'}))) {
			xhr.setRequestHeader(name, value);
		}
		xhr.upload.onprogress = event => {
			if (event.lengthComputable) {
				onProgress?.(event.loaded / event.total);
			}
		};
		xhr.onload = () => {
			if (xhr.status >= 200 && xhr.status < 300) {
				resolve(JSON.parse(xhr.responseText) as Backup);
				return;
			}
			if (xhr.status === 401 && signedIn && unauthorizedListener) {
				unauthorizedListener();
			}
			let message = xhr.responseText || `${xhr.status} ${xhr.statusText}`;
			try {
				const json = JSON.parse(xhr.responseText);
				if (json && typeof json.error === 'string') {
					message = json.description ? `${json.error}: ${json.description}` : json.error;
				}
			} catch {
				// Plain text error
			}
			reject(new ApiError(xhr.status, message));
		};
		xhr.onerror = () => reject(new ApiError(0, 'The upload failed, the server could not be reached'));
		xhr.send(file);
	});
}

/**
 * Escapes a Go module path or version for the module proxy protocol, every upper case letter becomes ! and the lower case letter.
 */
export function goEscape(value: string): string {
	return value.replace(/[A-Z]/g, letter => `!${letter.toLowerCase()}`);
}

/**
 * Maps the stored path of a file to the url path the format handler of the repository serves it at.
 */
function downloadPath(repository: Pick<Repository, 'type'>, file: FileEntry): string {
	const encodePath = (path: string) => path.split('/').map(enc).join('/');
	switch (repository.type) {
		case 'npm': {
			// Stored as {name}/-/{tarball}, scoped names are sent with an encoded slash
			const index = file.path.lastIndexOf('/-/');
			return index < 0 ? encodePath(file.path) : `${enc(file.path.substring(0, index))}/-/${enc(file.path.substring(index + 3))}`;
		}
		case 'nuget':
			return `v3-flatcontainer/${encodePath(file.path)}`;
		case 'cargo':
			return file.packageName && file.version ? `api/v1/crates/${enc(file.packageName)}/${enc(file.version)}/download` : encodePath(file.path);
		case 'go':
			// Stored unescaped as {module}/@v/{version}.{zip,mod,info}, the proxy protocol escapes upper case letters
			return encodePath(goEscape(file.path));
		case 'oci': {
			// Blobs are stored as blobs/sha256/{hex} and shared by all images, manifests as {image}/manifests/sha256/{hex}
			const blob = /^blobs\/sha256\/([a-f0-9]{64})$/.exec(file.path);
			if (blob) {
				return `v2/blob/blobs/sha256:${blob[1]}`;
			}
			const manifest = /^(.+)\/manifests\/sha256\/([a-f0-9]{64})$/.exec(file.path);
			return manifest ? `v2/${manifest[1]}/manifests/sha256:${manifest[2]}` : encodePath(file.path);
		}
		default:
			return encodePath(file.path);
	}
}

/**
 * The url path of a file of a repository.
 */
export function filePath(repository: Pick<Repository, 'type' | 'name'>, file: FileEntry): string {
	return `/${repository.type}/${enc(repository.name)}/${downloadPath(repository, file)}`;
}

/**
 * Downloads a file of a repository. A plain link carries no authorization header, so a signed in user first gets a single use ticket
 * for the path, the browser then streams the download to disk instead of buffering the whole file in memory.
 */
export async function downloadFile(repository: Pick<Repository, 'type' | 'name'>, file: FileEntry): Promise<void> {
	const path = filePath(repository, file);
	const url = signedIn ? (await request<{ url: string }>('POST', '/api/downloads', {path})).url : path;
	const link = document.createElement('a');
	link.href = url;
	link.download = file.path.substring(file.path.lastIndexOf('/') + 1);
	document.body.appendChild(link);
	link.click();
	link.remove();
}

/**
 * Deletes a stored file, used for the files of generic repositories and the cached files of remote repositories.
 */
export async function deleteFile(repository: Pick<Repository, 'type' | 'name'>, file: FileEntry): Promise<void> {
	await send('DELETE', filePath(repository, file));
}

/**
 * Uploads files with the web ui upload endpoint, which publishes them like the native client of the repository type.
 * XMLHttpRequest instead of fetch, only it reports the progress of a request body.
 */
export function uploadFiles(repository: string, fields: Record<string, string>, files: { name: string; file: File }[], onProgress?: (fraction: number) => void, signal?: AbortSignal): Promise<UploadResult> {
	const form = new FormData();
	for (const [name, value] of Object.entries(fields)) {
		if (value.trim() !== '') {
			form.append(name, value.trim());
		}
	}
	for (const {name, file} of files) {
		form.append(name, file, file.name);
	}
	return new Promise((resolve, reject) => {
		const xhr = new XMLHttpRequest();
		xhr.open('POST', `/api/repositories/${refPath(repository)}/upload`);
		for (const [name, value] of Object.entries(headers())) {
			xhr.setRequestHeader(name, value);
		}
		xhr.upload.onprogress = event => {
			if (event.lengthComputable) {
				onProgress?.(event.loaded / event.total);
			}
		};
		xhr.onload = () => {
			if (xhr.status >= 200 && xhr.status < 300) {
				resolve(JSON.parse(xhr.responseText) as UploadResult);
				return;
			}
			if (xhr.status === 401 && signedIn && unauthorizedListener) {
				unauthorizedListener();
			}
			let message = xhr.responseText || `${xhr.status} ${xhr.statusText}`;
			try {
				const json = JSON.parse(xhr.responseText);
				if (json && typeof json.error === 'string') {
					message = json.description ? `${json.error}: ${json.description}` : json.error;
				}
			} catch {
				// Plain text error
			}
			reject(new ApiError(xhr.status, message));
		};
		xhr.onerror = () => reject(new ApiError(0, 'The upload failed, the server could not be reached'));
		xhr.onabort = () => reject(new ApiError(0, 'The upload was cancelled'));
		signal?.addEventListener('abort', () => xhr.abort());
		xhr.send(form);
	});
}
