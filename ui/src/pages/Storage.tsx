import {type FormEvent, useEffect, useRef, useState} from 'react';
import {api} from '../api';
import {Icon} from '../components/icons';
import {Select} from '../components/Select';
import {Badge, Button, Card, ConfirmDialog, Empty, ErrorBox, errorText, Field, Menu, Modal, PageHeader, Segmented, Spinner, Toggle, Tooltip} from '../components/ui';
import {formatBytes, formatDate, formatNumber, formatRelative} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import {type HostKey, OPEN_MIGRATION_STATES, type StorageLocation, type StorageLocationRequest, type StorageLocationState, type StorageLocationType, type StorageMarkerState, type StorageMigration, type StorageMigrationState, type TemporaryFilesCleared} from '../types';

/** How often the locations and migrations are reloaded while a migration is queued or running. */
const POLL_MILLIS = 3000;
/** The ended migrations listed before the list is expanded. */
const PAST_MIGRATIONS = 5;
/** The highest minimum age of cleared temporary files the server accepts, a year in minutes. */
const MAX_CLEAR_AGE = 525_600;

/**
 * The storage locations of the blobs, the migrations between them and the temporary directory, administrators only.
 */
export function Storage() {
	const {notify} = useSession();
	const locations = useAsync(() => api.storageLocations(), []);
	const migrations = useAsync(() => api.storageMigrations(), []);
	const [creating, setCreating] = useState(false);
	const [editing, setEditing] = useState<StorageLocation | null>(null);
	const [deleting, setDeleting] = useState<StorageLocation | null>(null);
	const [migrating, setMigrating] = useState<StorageLocation | null>(null);
	const [testing, setTesting] = useState<string | null>(null);

	// A migration runs in the background, its progress is polled until it is paused or ended
	// A sweep runs in the job storage-sweep, its progress is polled the same way
	const moving = (migrations.data ?? []).some(migration => migration.state === 'queued' || migration.state === 'running')
		|| (locations.data ?? []).some(location => location.fullSweep?.running === true || location.fullSweep?.requested === true);
	const {reload: reloadLocations} = locations;
	const {reload: reloadMigrations} = migrations;
	useEffect(() => {
		if (!moving) {
			return;
		}
		const timer = setInterval(() => {
			reloadMigrations();
			reloadLocations();
		}, POLL_MILLIS);
		return () => clearInterval(timer);
	}, [moving, reloadMigrations, reloadLocations]);
	// The locations change once more when a migration ends (state, write target, usage), they are loaded again after the last poll
	const wasMoving = useRef(false);
	useEffect(() => {
		if (wasMoving.current && !moving) {
			reloadLocations();
		}
		wasMoving.current = moving;
	}, [moving, reloadLocations]);

	const reloadAll = () => {
		reloadLocations();
		reloadMigrations();
	};

	const test = async (location: StorageLocation, saved?: string) => {
		setTesting(location.id);
		try {
			const result = await api.testStorageLocation(location.id);
			const prefix = saved ? `${saved}, ` : '';
			notify(result.success ? `${prefix}${location.name} works (${result.durationMillis} ms)` : `${prefix}test of ${location.name} failed: ${result.message}`, result.success ? 'success' : 'error');
			reloadLocations();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setTesting(null);
		}
	};

	const makeWriteTarget = async (location: StorageLocation) => {
		try {
			await api.setWriteTarget(location.id);
			notify(`New blobs are written to ${location.name}`);
			reloadLocations();
		} catch (e) {
			notify(errorText(e), 'error');
		}
	};

	const sweep = async (location: StorageLocation) => {
		try {
			await api.sweepStorageLocation(location.id);
			notify(`Full sweep of ${location.name} started, its result is shown in the location and in the summary of the job storage-sweep`);
			reloadLocations();
		} catch (e) {
			notify(errorText(e), 'error');
		}
	};

	const changeState = async (location: StorageLocation, state: 'active' | 'read_only') => {
		try {
			await api.updateStorageLocation(location.id, {state});
			notify(state === 'read_only' ? `${location.name} is read only` : `${location.name} is active`);
			reloadLocations();
		} catch (e) {
			notify(errorText(e), 'error');
		}
	};

	const list = locations.data ?? [];

	return (
		<>
			<PageHeader
				title="Storage"
				subtitle="Where the content of artifacts is stored. Every blob lives in one location, new blobs go to the write target, and migrations move blobs between locations in the background."
				actions={<Button variant="primary" onClick={() => setCreating(true)}><Icon name="plus" size={16}/>New location</Button>}
			/>
			<div className="stack">
				<Card title="Locations">
					{locations.error && <ErrorBox error={locations.error} onRetry={reloadLocations}/>}
					{!locations.data ? (!locations.error && <Spinner rows={3}/>) : list.length === 0 ? <Empty title="No storage locations"/> : (
						<div className="storage-locations">
							{list.map(location => (
								<LocationCard key={location.id} location={location} locations={list} testing={testing === location.id} onTest={() => test(location)} onEdit={() => setEditing(location)}
											  onWriteTarget={() => makeWriteTarget(location)} onState={state => changeState(location, state)} onMigrate={() => setMigrating(location)}
											  onSweep={() => sweep(location)} onDelete={() => setDeleting(location)}/>
							))}
						</div>
					)}
				</Card>
				<Migrations migrations={migrations.data} error={migrations.error} onRetry={reloadMigrations} onChanged={reloadAll}/>
				<TemporaryDirectory/>
				<p className="muted small">
					The parallelism and bandwidth limit of migrations, the minimum age of cleared temporary files and the interval of full sweeps are
					changed in the <a className="link" href={href('storage', 'settings')}>storage settings</a>.
				</p>
			</div>

			{/* A saved location is tested right away, its marker and the test result decide whether it can receive blobs */}
			{creating && <LocationDialog onClose={() => setCreating(false)} onSaved={location => {
				setCreating(false);
				reloadLocations();
				test(location, `Location ${location.name} created`);
			}}/>}
			{editing && <LocationDialog location={editing} onClose={() => setEditing(null)} onSaved={location => {
				setEditing(null);
				reloadLocations();
				test(location, `Location ${location.name} saved`);
			}}/>}
			{migrating && <MigrationDialog source={migrating} locations={list} onClose={() => setMigrating(null)} onStarted={migration => {
				setMigrating(null);
				reloadAll();
				notify(`Migration from ${migration.sourceName} to ${migration.targetName} started`);
			}}/>}
			{deleting && (
				<ConfirmDialog
					title="Delete storage location"
					confirmLabel="Delete"
					message={<>Delete the location <strong>{deleting.name}</strong>? It holds no blobs, the files in its directory are not touched.</>}
					onConfirm={async () => {
						await api.deleteStorageLocation(deleting.id);
						notify(`Location ${deleting.name} deleted`);
						reloadLocations();
					}}
					onClose={() => setDeleting(null)}
				/>
			)}
		</>
	);
}

const STATE_INFO: Record<StorageLocationState, { label: string; tone: 'success' | 'neutral' | 'warning'; description: string }> = {
	active: {label: 'active', tone: 'success', description: 'Blobs are read from this location and new blobs can be written to it, it can be the write target or the target of a migration.'},
	read_only: {label: 'read only', tone: 'neutral', description: 'Blobs are read from this location, nothing new is written to it. Mark it active again to use it as a target.'},
	draining: {label: 'draining', tone: 'warning', description: 'A migration moves the blobs away. Downloads keep working and nothing new is written to it, it gets its previous state back if the migration is cancelled.'},
};

const MARKER_INFO: Record<StorageMarkerState, { label: string; tone: 'success' | 'warning' | 'danger'; description: string }> = {
	verified: {label: 'marker verified', tone: 'success', description: 'The marker file .lartifactory-location in the root holds the id of this location, the directory is the one the location was created for.'},
	missing: {label: 'marker missing', tone: 'warning', description: 'The location holds blobs but its marker file is gone, e.g. a share that is not mounted. Its blobs answer 503 and sweeps skip it until the marker is back.'},
	foreign: {label: 'foreign marker', tone: 'danger', description: 'The marker file belongs to another location, two locations reach the same place. Nothing is read, written or deleted until it is fixed.'},
	unreachable: {label: 'unreachable', tone: 'warning', description: 'The marker file could not be read because the location could not be reached, test it again once the server or share is back.'},
};

const WRITE_TARGET_DESCRIPTION = 'New blobs are written to this location. There is always exactly one write target, it must be active and have a verified marker.';
const MIGRATING_DESCRIPTION = 'A migration of this location is queued, running or paused, see Migrations below.';

/** Why a location can not receive new blobs (write target or migration target), undefined if it can. */
function receiveBlocker(location: StorageLocation): string | undefined {
	if (location.state !== 'active') {
		return `It is ${STATE_INFO[location.state].label}, only an active location can receive blobs`;
	}
	if (location.markerState !== 'verified') {
		return location.markerState === null ? 'Its marker file was not checked yet, test the location first'
			: `Its marker file is not verified (${MARKER_INFO[location.markerState].label}), test the location and fix its directory first`;
	}
	return undefined;
}

/**
 * The marker file .lartifactory-location in the root of a location, it holds the id of the location so two locations can not point to the same place
 * and an unmounted share is noticed. A location with blobs and a missing marker answers 503 and is skipped by sweeps.
 */
function MarkerBadge({location}: { location: StorageLocation }) {
	if (location.markerState === null) {
		return <Tooltip content="The marker file is checked when the location is tested, test it before it receives blobs."><span className="faint small">marker not checked</span></Tooltip>;
	}
	const info = MARKER_INFO[location.markerState];
	return <Tooltip content={info.description}><Badge tone={info.tone}>{info.label}</Badge></Tooltip>;
}

function LocationCard({location, locations, testing, onTest, onEdit, onWriteTarget, onState, onMigrate, onSweep, onDelete}: {
	location: StorageLocation;
	locations: StorageLocation[];
	testing: boolean;
	onTest: () => void;
	onEdit: () => void;
	onWriteTarget: () => void;
	onState: (state: 'active' | 'read_only') => void;
	onMigrate: () => void;
	onSweep: () => void;
	onDelete: () => void;
}) {
	const state = STATE_INFO[location.state];
	const migrating = location.activeMigration !== null;
	const targets = locations.filter(other => other.id !== location.id && receiveBlocker(other) === undefined && other.activeMigration === null);
	const writeTargetBlocker = receiveBlocker(location);
	// A new, tested location is usually meant to become the write target, the step is offered right on the card
	const suggestWriteTarget = !location.writeTarget && writeTargetBlocker === undefined && location.blobCount === 0 && !migrating;
	const deleteReason = location.writeTarget ? 'It is the write target, make another location the write target first'
		: migrating ? 'A migration uses it'
			: location.blobCount > 0 ? `It holds ${formatNumber(location.blobCount)} blobs, migrate them to another location first` : undefined;

	return (
		<div className="storage-location-card">
			<div className="storage-location-head">
				<div className="storage-location">
					<span className="cell-inline">
						<strong>{location.name}</strong>
						<Badge>{location.type === 'sftp' ? 'SFTP' : 'local'}</Badge>
						{location.writeTarget && <Tooltip content={WRITE_TARGET_DESCRIPTION}><Badge tone="accent">write target</Badge></Tooltip>}
						<Tooltip content={state.description}><Badge tone={state.tone}>{state.label}</Badge></Tooltip>
						{migrating && <Tooltip content={MIGRATING_DESCRIPTION}><Badge tone="accent">migrating</Badge></Tooltip>}
						<MarkerBadge location={location}/>
					</span>
					<span className="muted small break">{describeLocation(location)}</span>
					{location.config.error && <span className="danger-text small">Invalid configuration: {location.config.error}</span>}
					{location.markerState !== null && location.markerState !== 'verified' && location.markerMessage && <span className="danger-text small break">{location.markerMessage}</span>}
				</div>
				<span className="row-actions">
					{suggestWriteTarget && <Button small variant="primary" onClick={onWriteTarget}><Icon name="check" size={14}/>Make write target</Button>}
					<Button small variant="ghost" disabled={testing} onClick={onTest}>{testing ? 'Testing…' : 'Test'}</Button>
					<Menu label="Location actions" items={[
						{label: 'Edit location', icon: 'settings', onSelect: onEdit},
						{
							label: 'Make write target', icon: 'check', onSelect: onWriteTarget, hidden: location.writeTarget || suggestWriteTarget, disabled: writeTargetBlocker !== undefined,
							title: writeTargetBlocker,
						},
						{
							label: 'Migrate to…', icon: 'promote', onSelect: onMigrate, disabled: migrating || targets.length === 0,
							title: migrating ? 'A migration of this location is already open' : 'Needs another active location with a verified marker and without a migration',
						},
						{
							label: 'Mark read only', icon: 'eye', onSelect: () => onState('read_only'), hidden: location.state !== 'active', disabled: location.writeTarget || migrating,
							title: location.writeTarget ? 'The write target must stay active, make another location the write target first' : 'A migration uses it, the target of a migration must stay active',
						},
						{label: 'Mark active', icon: 'play', onSelect: () => onState('active'), hidden: location.state !== 'read_only'},
						{
							label: 'Run full sweep now', icon: 'search', onSelect: onSweep, disabled: location.fullSweep?.running === true,
							title: location.fullSweep?.running ? 'A full sweep of this location is in progress' : undefined,
						},
						{label: 'Delete location', icon: 'trash', onSelect: onDelete, danger: true, disabled: deleteReason !== undefined, title: deleteReason},
					]}/>
				</span>
			</div>
			<dl className="storage-location-facts">
				<div>
					<dt>Blobs</dt>
					<dd>{formatNumber(location.blobCount)} <span className="muted">({formatBytes(location.usedBytes)})</span></dd>
				</div>
				<div>
					<dt>Space</dt>
					<dd><SpaceMeter free={location.freeBytes} total={location.totalBytes}/></dd>
				</div>
				<div>
					<dt>Last test</dt>
					<dd>
						{!location.lastTest ? <span className="faint small">{testing ? 'Testing…' : 'Not tested yet'}</span> : (
							<div className="storage-test small">
								<span className="cell-inline">
									<Tooltip content={`${location.lastTest.success ? 'Marker checked, probe file written, read back and deleted.' : `Failed: ${location.lastTest.message}.`} Tested ${formatDate(location.lastTest.testedAt)}.`}>
										{location.lastTest.success ? <Badge tone="success">passed</Badge> : <Badge tone="danger">failed</Badge>}
									</Tooltip>
									<span className="muted nowrap">{formatRelative(location.lastTest.testedAt)} · {location.lastTest.durationMillis} ms</span>
								</span>
								{!location.lastTest.success && <span className="danger-text break">{location.lastTest.message}</span>}
							</div>
						)}
					</dd>
				</div>
				<div>
					<dt>Full sweep</dt>
					<dd className="small"><SweepCell location={location}/></dd>
				</div>
			</dl>
		</div>
	);
}

/**
 * The full sweep of a location: in progress with its prefixes, waiting for the job, or the end and result of the last one.
 * Missing blobs are shown in red, a blob the database records but the location does not hold can not be served.
 */
function SweepCell({location}: { location: StorageLocation }) {
	const sweep = location.fullSweep;
	if (!sweep || (!sweep.running && !sweep.requested && !sweep.finishedAt)) {
		return <span className="faint">Never swept</span>;
	}
	const counts = `${formatNumber(sweep.deletedBlobs)} stray or orphaned deleted, ${formatNumber(sweep.deletedParts)} leftover temporary files deleted`;
	return (
		<div className="storage-test">
			<span className="cell-inline">
				<Tooltip content={sweep.running ? `The sweep lists the location prefix by prefix, it continues with every run of the job storage-sweep. So far ${counts}.`
					: sweep.requested ? 'The sweep starts with the next run of the job storage-sweep.' : `The last full sweep ended: ${counts}.`}>
					{sweep.running ? <Badge tone="accent">running</Badge> : sweep.requested ? <Badge tone="neutral">queued</Badge> : <Badge tone="success">done</Badge>}
				</Tooltip>
				<span className="muted nowrap">
					{sweep.running ? `${sweep.sweptPrefixes} of ${sweep.totalPrefixes} prefixes` : sweep.finishedAt ? formatRelative(sweep.finishedAt) : 'waits for the job'}
				</span>
			</span>
			{sweep.missingBlobs > 0 && <span className="danger-text">{formatNumber(sweep.missingBlobs)} blobs missing</span>}
		</div>
	);
}

function describeLocation(location: StorageLocation): string {
	const config = location.config;
	if (location.type === 'local') {
		const path = config.effectivePath ?? config.path ?? '';
		return config.followsStoragePath ? `${path} (follows ARTIFACTORY_STORAGE_PATH)` : path;
	}
	const port = config.port !== null && config.port !== 22 ? `:${config.port}` : '';
	return `${config.username ?? ''}@${config.host ?? ''}${port}${config.baseDirectory ? `/${config.baseDirectory.replace(/^\/+/, '')}` : ''}`;
}

/**
 * The used share of the disk or remote space of a location, many sftp servers can not tell their free space.
 */
function SpaceMeter({free, total}: { free: number | null; total: number | null }) {
	if (free === null || total === null || total <= 0) {
		return <span className="faint small" title="The location does not report its free space">unknown</span>;
	}
	const share = Math.min(100, Math.max(0, ((total - free) / total) * 100));
	const tone = share >= 95 ? 'var(--danger)' : share >= 80 ? 'var(--warning)' : 'var(--accent)';
	return (
		<div className="storage-space">
			<span className="small nowrap"><strong>{formatBytes(free)}</strong> <span className="muted">free of {formatBytes(total)}</span></span>
			<div className="meter" role="meter" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(share)} aria-label="Space used" title={`${Math.round(share)} % used`}>
				<span style={{width: `${share}%`, background: tone}}/>
			</div>
		</div>
	);
}

/**
 * Creates a storage location, or edits one when it is given. Secrets are never shown, they are kept unless new ones are entered or they are removed.
 */
function LocationDialog({location, onClose, onSaved}: { location?: StorageLocation; onClose: () => void; onSaved: (location: StorageLocation) => void }) {
	const config = location?.config;
	const inlineKey = Boolean(config?.privateKeyConfigured && !config.privateKeyPath);
	const [type, setType] = useState<StorageLocationType>(location?.type ?? 'local');
	const [name, setName] = useState(location?.name ?? '');
	const [path, setPath] = useState(config?.path ?? '');
	const [host, setHost] = useState(config?.host ?? '');
	const [port, setPort] = useState(String(config?.port ?? 22));
	const [username, setUsername] = useState(config?.username ?? '');
	const [baseDirectory, setBaseDirectory] = useState(config?.baseDirectory ?? '');
	const [keySource, setKeySource] = useState<'file' | 'inline'>(inlineKey ? 'inline' : 'file');
	const [privateKeyPath, setPrivateKeyPath] = useState(config?.privateKeyPath ?? '');
	const [privateKey, setPrivateKey] = useState('');
	const [passphrase, setPassphrase] = useState('');
	const [password, setPassword] = useState('');
	const [clearPrivateKey, setClearPrivateKey] = useState(false);
	const [clearPassword, setClearPassword] = useState(false);
	const [fingerprint, setFingerprint] = useState(config?.hostKeyFingerprint ?? '');
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();

	// The blobs of a location stay where they are, the place it points to can only change once they are migrated away
	const locked = location !== undefined && location.blobCount > 0;
	const lockedHint = 'The location holds blobs, migrate them away to change this';
	const portNumber = Number(port);
	const validPort = Number.isInteger(portNumber) && portNumber >= 1 && portNumber <= 65535;
	const keyConfigured = Boolean(config?.privateKeyConfigured);
	const newKey = keySource === 'file' ? privateKeyPath.trim() !== '' && privateKeyPath.trim() !== (config?.privateKeyPath ?? '') : privateKey.trim() !== '';
	const hasAuthentication = (!clearPrivateKey && (keyConfigured || newKey)) || (!clearPassword && (Boolean(config?.passwordConfigured) || password !== ''));
	const complete = name.trim() !== '' && (type === 'local' || (host.trim() !== '' && username.trim() !== '' && validPort && fingerprint.trim() !== '' && hasAuthentication));

	const body = (): StorageLocationRequest => {
		const changed = (value: string, current: string | null | undefined) => (location && value === (current ?? '') ? undefined : value);
		const request: StorageLocationRequest = {name: changed(name.trim(), location?.name)};
		if (!location) {
			request.type = type;
		}
		if (type === 'local') {
			// Empty follows ARTIFACTORY_STORAGE_PATH
			request.path = changed(path.trim(), config?.path);
			return request;
		}
		request.host = changed(host.trim(), config?.host);
		request.port = location && portNumber === config?.port ? undefined : portNumber;
		request.username = changed(username.trim(), config?.username);
		request.baseDirectory = changed(baseDirectory.trim(), config?.baseDirectory);
		request.hostKeyFingerprint = changed(fingerprint.trim(), config?.hostKeyFingerprint);
		if (clearPrivateKey) {
			request.clearPrivateKey = true;
		} else {
			if (newKey) {
				if (keySource === 'file') {
					request.privateKeyPath = privateKeyPath.trim();
				} else {
					request.privateKey = privateKey.trim() + '\n';
				}
			}
			// A new key drops the stored passphrase, the passphrase is sent with it or on its own to replace the stored one
			request.passphrase = passphrase || undefined;
		}
		if (clearPassword) {
			request.clearPassword = true;
		} else {
			request.password = password || undefined;
		}
		return request;
	};

	const submit = async (event: FormEvent) => {
		event.preventDefault();
		setBusy(true);
		setError(undefined);
		try {
			onSaved(location ? await api.updateStorageLocation(location.id, body()) : await api.createStorageLocation(body()));
		} catch (e) {
			setError(errorText(e));
			setBusy(false);
		}
	};

	return (
		<Modal title={location ? `Edit ${location.name}` : 'New storage location'} onClose={onClose} wide>
			<form className="form" onSubmit={submit}>
				{!location && (
					<Field group label="Type" hint={type === 'local' ? 'A directory of this server, also a network share mounted on the host (SMB/CIFS, NFS, WebDAV or FTP via rclone or davfs)' : 'A remote server reached over SSH, e.g. a Hetzner Storage Box'}>
						<Segmented<StorageLocationType> label="Type" value={type} onChange={setType} options={[
							{id: 'local', label: 'Local directory', icon: 'folder'},
							{id: 'sftp', label: 'SFTP', icon: 'storage'},
						]}/>
					</Field>
				)}
				<Field label="Name" hint="Lowercase letters, digits, dots, dashes and underscores, e.g. hetzner-box or nas">
					<input value={name} onChange={event => setName(event.target.value)} required autoFocus pattern="[a-z0-9][a-z0-9._\-]{0,63}" maxLength={64} autoComplete="off"/>
				</Field>

				{type === 'local' ? (
					<>
						<Field label="Directory" hint={<>{locked && <>{lockedHint}. </>}An absolute directory, blobs are stored below its <code>blobs</code> folder. Leave empty to follow <code>ARTIFACTORY_STORAGE_PATH</code>.
							{config?.effectivePath && <> Currently used: <code>{config.effectivePath}</code></>}</>}>
							<input value={path} onChange={event => setPath(event.target.value)} placeholder={config?.followsStoragePath && config.effectivePath ? config.effectivePath : 'Follows ARTIFACTORY_STORAGE_PATH'} autoComplete="off" spellCheck={false} readOnly={locked}/>
						</Field>
						<p className="muted small">
							Network storage over SMB, NFS, WebDAV or FTP is used by mounting it on the host (or into the container) and adding the mount point as a local location.
							Those protocols are not built in because plain FTP is unencrypted, SMB is not meant for the internet and WebDAV has no reliable rename.
						</p>
					</>
				) : (
					<>
						<SftpHelp/>
						<div className="form-row">
							<Field label="Host" hint={locked ? lockedHint : undefined}>
								<input value={host} onChange={event => setHost(event.target.value)} required placeholder="u123456.your-storagebox.de" autoComplete="off" spellCheck={false} readOnly={locked}/>
							</Field>
							<Field label="Port" hint="22 by default, Hetzner Storage Boxes use 23">
								<input type="number" min={1} max={65535} step={1} value={port} onChange={event => setPort(event.target.value)} required className="input-number"/>
							</Field>
						</div>
						<div className="form-row">
							<Field label="Username" hint={locked ? lockedHint : 'For a Storage Box the sub account, e.g. u123456-sub1'}>
								<input value={username} onChange={event => setUsername(event.target.value)} required autoComplete="off" spellCheck={false} readOnly={locked}/>
							</Field>
							<Field label="Base directory" hint={locked ? lockedHint : 'Relative to the directory the user starts in, empty for that directory'}>
								<input value={baseDirectory} onChange={event => setBaseDirectory(event.target.value)} placeholder={locked ? '' : 'artifactory'} autoComplete="off" spellCheck={false} readOnly={locked}/>
							</Field>
						</div>
						<HostKeyField host={host.trim()} port={validPort ? portNumber : undefined} fingerprint={fingerprint} onChange={setFingerprint} pinned={config?.hostKeyFingerprint ?? null}/>

						<Field group label="Private key" hint={keyConfigured && !clearPrivateKey
							? (inlineKey ? 'An inline key is configured, paste a new key to replace it' : 'A key file is configured, a new path or a pasted key replaces it')
							: 'An OpenSSH private key, ed25519 recommended. A key file mounted read only into the server is safer than a pasted key, which is stored in the database.'}>
							<Segmented<'file' | 'inline'> label="Key source" value={keySource} onChange={setKeySource} options={[
								{id: 'file', label: 'Key file on the server'},
								{id: 'inline', label: 'Paste key'},
							]}/>
						</Field>
						{keySource === 'file' ? (
							<Field label="Key file path">
								<input value={privateKeyPath} onChange={event => setPrivateKeyPath(event.target.value)} placeholder="/run/secrets/storagebox_ed25519" autoComplete="off" spellCheck={false} disabled={clearPrivateKey}/>
							</Field>
						) : (
							<Field label="Private key">
								<textarea value={privateKey} onChange={event => setPrivateKey(event.target.value)} rows={5} spellCheck={false} disabled={clearPrivateKey}
										  placeholder={inlineKey ? 'Configured, leave empty to keep' : '-----BEGIN OPENSSH PRIVATE KEY-----'}/>
							</Field>
						)}
						<Field label="Key passphrase" hint={config?.passphraseConfigured ? 'A new key drops the stored passphrase, enter it again if the new key has one' : 'Only if the key is encrypted'}>
							<input type="password" value={passphrase} onChange={event => setPassphrase(event.target.value)} autoComplete="new-password" disabled={clearPrivateKey}
								   placeholder={config?.passphraseConfigured ? 'Configured, leave empty to keep' : 'None'}/>
						</Field>
						{keyConfigured && (
							<label className="checkbox-inline">
								<input type="checkbox" checked={clearPrivateKey} onChange={event => setClearPrivateKey(event.target.checked)}/>
								<span>Remove the private key and its passphrase</span>
							</label>
						)}
						<Field label="Password" hint="Discouraged, a key can not be guessed and never reaches the server. Only used when no key is configured or the key is rejected.">
							<input type="password" value={password} onChange={event => setPassword(event.target.value)} autoComplete="new-password" disabled={clearPassword}
								   placeholder={config?.passwordConfigured ? 'Configured, leave empty to keep' : 'None'}/>
						</Field>
						{config?.passwordConfigured && (
							<label className="checkbox-inline">
								<input type="checkbox" checked={clearPassword} onChange={event => setClearPassword(event.target.checked)}/>
								<span>Remove the stored password</span>
							</label>
						)}
						{!hasAuthentication && <span className="muted small">A private key or a password is required.</span>}
					</>
				)}
				{error && <ErrorBox error={error}/>}
				<div className="modal-footer">
					<Button onClick={onClose} disabled={busy}>Cancel</Button>
					<Button variant="primary" type="submit" disabled={busy || !complete}>{busy ? 'Saving…' : location ? 'Save location' : 'Create location'}</Button>
				</div>
			</form>
		</Modal>
	);
}

/**
 * Why SFTP and how a Hetzner Storage Box sub account is prepared for it.
 */
function SftpHelp() {
	return (
		<details className="storage-help">
			<summary>Why SFTP, and how to set up a Hetzner Storage Box</summary>
			<p>
				SFTP encrypts the connection, authenticates with a key instead of a password and pins the host key of the server,
				so blobs can be stored on a server reached over the internet without a man in the middle being able to read or change them.
			</p>
			<ol>
				<li>In the Hetzner console, create a sub account of the Storage Box and restrict it to its own subdirectory, e.g. <code>artifactory</code>.</li>
				<li>Enable SSH support (and disable Samba, WebDAV and external reachability you do not need) for the sub account.</li>
				<li>Create a key pair, e.g. <code>ssh-keygen -t ed25519 -f storagebox_ed25519</code>, and upload the public key to <code>.ssh/authorized_keys</code> of the sub account
					(<code>ssh-copy-id -p 23 -s -i storagebox_ed25519 u123456-sub1@u123456.your-storagebox.de</code>).</li>
				<li>Use port <code>23</code>, the sub account as username, leave the base directory empty (the sub account starts in its own folder) and fetch the host key below.</li>
				<li>Mount the private key read only into the server and enter its path, or paste it here.</li>
			</ol>
		</details>
	);
}

/**
 * The pinned SHA256 host key fingerprint. A fetched key is only taken over after the administrator confirmed it, there is no silent trust on first use.
 */
function HostKeyField({host, port, fingerprint, onChange, pinned}: { host: string; port: number | undefined; fingerprint: string; onChange: (value: string) => void; pinned: string | null }) {
	const [fetching, setFetching] = useState(false);
	const [candidate, setCandidate] = useState<HostKey | null>(null);
	const [error, setError] = useState<string>();

	const lookup = async () => {
		setFetching(true);
		setError(undefined);
		setCandidate(null);
		try {
			setCandidate(await api.hostKey(host, port));
		} catch (e) {
			setError(errorText(e));
		} finally {
			setFetching(false);
		}
	};

	return (
		<>
			<Field label="Host key fingerprint" hint="The SHA256 fingerprint of the server key, connections presenting another key are rejected. Fetch it or paste the one your provider publishes.">
				<div className="inline-form">
					<input className="storage-fingerprint" value={fingerprint} onChange={event => onChange(event.target.value)} required placeholder="SHA256:…" autoComplete="off" spellCheck={false}/>
					<Button small onClick={lookup} disabled={fetching || !host}>{fetching ? 'Connecting…' : 'Fetch host key'}</Button>
				</div>
			</Field>
			{error && <ErrorBox error={error}/>}
			{candidate && (
				<div className="notice storage-host-key">
					<span>
						<strong>{candidate.host}:{candidate.port}</strong> presented a <code>{candidate.type}</code> key with the fingerprint
					</span>
					<code className="break">{candidate.fingerprint}</code>
					{candidate.fingerprint === fingerprint.trim() ? <span className="muted small">This is the fingerprint already entered.</span> : (
						<span className="muted small">
							Compare it with the fingerprint your provider publishes (Hetzner lists the Storage Box host keys in its documentation) or with
							the output of <code>ssh-keygen -lf</code> on the server before you trust it.
							{pinned && candidate.fingerprint !== pinned && <strong className="danger-text"> It differs from the pinned fingerprint.</strong>}
						</span>
					)}
					<span className="cell-inline">
						{candidate.fingerprint !== fingerprint.trim() && <Button small variant="primary" onClick={() => {
							onChange(candidate.fingerprint);
							setCandidate(null);
						}}><Icon name="check" size={14}/>Trust this key</Button>}
						<Button small variant="ghost" onClick={() => setCandidate(null)}>Discard</Button>
					</span>
				</div>
			)}
		</>
	);
}

/**
 * Starts a migration of all blobs of a location to another active location.
 */
function MigrationDialog({source, locations, onClose, onStarted}: { source: StorageLocation; locations: StorageLocation[]; onClose: () => void; onStarted: (migration: StorageMigration) => void }) {
	const candidates = locations.filter(location => location.id !== source.id);
	const blocker = (location: StorageLocation) => location.activeMigration !== null ? 'A migration of it is open' : receiveBlocker(location);
	const usable = (location: StorageLocation) => blocker(location) === undefined;
	const [target, setTarget] = useState(candidates.find(usable)?.id ?? '');
	const [verify, setVerify] = useState(true);
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();
	const targetLocation = candidates.find(location => location.id === target);
	const targetName = targetLocation?.name ?? 'the target';
	// Many sftp servers can not tell their free space, the warning is only shown when it is known
	const tooSmall = targetLocation?.freeBytes != null && targetLocation.freeBytes < source.usedBytes;

	const submit = async (event: FormEvent) => {
		event.preventDefault();
		setBusy(true);
		setError(undefined);
		try {
			onStarted(await api.startStorageMigration({source: source.id, target, verify}));
		} catch (e) {
			setError(errorText(e));
			setBusy(false);
		}
	};

	return (
		<Modal title={`Migrate ${source.name}`} onClose={onClose}>
			<form className="form" onSubmit={submit}>
				<p className="muted">
					Moves all {formatNumber(source.blobCount)} blobs ({formatBytes(source.usedBytes)}) of <strong>{source.name}</strong> to another location in the background.
					While it runs, {source.name} is draining: downloads keep working and nothing new is written to it. Progress is saved, a restart continues the migration.
				</p>
				<Field label="Target" hint="Only active locations with a verified marker file and without an open migration can receive blobs, test a location to check its marker">
					<Select label="Target" value={target} onChange={setTarget} placeholder="Choose a location" options={candidates.map(location => ({
						value: location.id,
						label: location.name,
						hint: usable(location) ? (location.type === 'sftp' ? 'SFTP' : 'local')
							: location.activeMigration !== null ? 'migrating' : location.state !== 'active' ? STATE_INFO[location.state].label
								: location.markerState === null ? 'marker not checked' : MARKER_INFO[location.markerState].label,
						disabled: !usable(location),
					}))}/>
				</Field>
				<p className="muted small">
					Each blob is deleted from {source.name} one hour after it moved to {targetName}, so downloads that opened it just before still finish.
					The migration keeps no second copy, make backups with an external tool such as restic or borg.
				</p>
				<Toggle checked={verify} onChange={setVerify} label="Verify every copy"
						description={`Reads each blob back from ${targetName} and compares its SHA-256 before the location is switched. Costs a second transfer, recommended for remote targets.`}/>
				{tooSmall && targetLocation && (
					<div className="notice notice-warning small">
						{targetName} has {formatBytes(targetLocation.freeBytes!)} free, less than the {formatBytes(source.usedBytes)} of {source.name}. The migration fails once the target is full.
					</div>
				)}
				{source.writeTarget && (
					<div className="notice small">
						{source.name} is the write target. The write target moves to {targetName} when the migration starts, so new uploads go there right away.
					</div>
				)}
				{error && <ErrorBox error={error}/>}
				<div className="modal-footer">
					<Button onClick={onClose} disabled={busy}>Cancel</Button>
					<Button variant="primary" type="submit" disabled={busy || !target}>{busy ? 'Starting…' : 'Start migration'}</Button>
				</div>
			</form>
		</Modal>
	);
}

const MIGRATION_INFO: Record<StorageMigrationState, { tone: 'accent' | 'neutral' | 'warning' | 'success' | 'danger'; description: string }> = {
	queued: {tone: 'neutral', description: 'The migration waits to be started in the background.'},
	running: {tone: 'accent', description: 'Blobs are copied to the target, the source is draining. Progress is saved, a restart continues the migration.'},
	paused: {tone: 'warning', description: 'Paused after the blobs in progress, resume it to continue. The source stays draining while it is paused.'},
	completed: {tone: 'success', description: 'All blobs were moved to the target.'},
	failed: {tone: 'danger', description: 'The migration stopped with an error or blobs failed after their retry. The blobs moved so far stay in the target.'},
	cancelled: {tone: 'neutral', description: 'Cancelled by an administrator. The blobs moved so far stay in the target, the source got its state from before the migration back.'},
};

function Migrations({migrations, error, onRetry, onChanged}: { migrations: StorageMigration[] | undefined; error: Error | undefined; onRetry: () => void; onChanged: () => void }) {
	const [all, setAll] = useState(false);
	const sorted = [...(migrations ?? [])].sort((a, b) => b.createdAt.localeCompare(a.createdAt));
	const open = sorted.filter(migration => OPEN_MIGRATION_STATES.includes(migration.state));
	const past = sorted.filter(migration => !OPEN_MIGRATION_STATES.includes(migration.state));
	const shown = [...open, ...(all ? past : past.slice(0, PAST_MIGRATIONS))];

	return (
		<Card title="Migrations" actions={past.length > PAST_MIGRATIONS && <Button small variant="ghost" onClick={() => setAll(value => !value)}>{all ? 'Show recent' : `Show all ${sorted.length}`}</Button>}>
			<p className="muted small card-intro">
				Use Migrate to… on a location to move its blobs. Single failed blobs are retried once at the end, a migration then ends as completed or failed.
				Cancelling keeps the blobs moved so far in the target.
			</p>
			{error && <ErrorBox error={error} onRetry={onRetry}/>}
			{!migrations ? (!error && <Spinner rows={2}/>) : shown.length === 0 ? <Empty title="No migrations yet"/> : shown.map(migration => (
				<MigrationRow key={migration.id} migration={migration} onChanged={onChanged}/>
			))}
		</Card>
	);
}

function MigrationRow({migration, onChanged}: { migration: StorageMigration; onChanged: () => void }) {
	const {notify} = useSession();
	const [busy, setBusy] = useState(false);
	const [cancelling, setCancelling] = useState(false);
	const open = OPEN_MIGRATION_STATES.includes(migration.state);

	const control = async (action: 'pause' | 'resume') => {
		setBusy(true);
		try {
			await api.controlStorageMigration(migration.id, action);
			notify(action === 'pause' ? 'Migration paused after the blobs in progress' : 'Migration resumed');
			onChanged();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setBusy(false);
		}
	};

	return (
		<div className="job">
			<div className="job-head">
				<div>
					<span className="cell-inline">
						<strong>{migration.sourceName} → {migration.targetName}</strong>
						<Tooltip content={MIGRATION_INFO[migration.state].description}><Badge tone={MIGRATION_INFO[migration.state].tone}>{migration.state}</Badge></Tooltip>
						{migration.verify && <Tooltip content="Every copy is read back from the target and compared with its SHA-256 before the blob is switched."><Badge>verified</Badge></Tooltip>}
					</span>
					<span className="muted small">
						{migration.startedAt ? `Started ${formatRelative(migration.startedAt)}` : `Created ${formatRelative(migration.createdAt)}`}
						{migration.createdBy && ` by ${migration.createdBy}`}
						{migration.finishedAt && ` · ended ${formatRelative(migration.finishedAt)}`}
					</span>
				</div>
				{open && (
					<span className="cell-inline">
						{migration.state === 'paused'
							? <Button small onClick={() => control('resume')} disabled={busy}><Icon name="play" size={14}/>Resume</Button>
							: <Button small onClick={() => control('pause')} disabled={busy}><Icon name="pause" size={14}/>Pause</Button>}
						<Button small variant="ghost" className="danger-text" onClick={() => setCancelling(true)} disabled={busy}>Cancel</Button>
					</span>
				)}
			</div>
			<div className="storage-progress">
				<Progress label="Blobs" done={migration.movedBlobs} total={migration.totalBlobs} ended={migration.state === 'completed'} format={value => formatNumber(value)}/>
				<Progress label="Bytes" done={migration.movedBytes} total={migration.totalBytes} ended={migration.state === 'completed'} format={formatBytes}/>
			</div>
			<div className="job-run small">
				<span className="cell-inline muted">
					{migration.state === 'running' && <span>{migration.bytesPerSecond !== null ? `${formatBytes(migration.bytesPerSecond)}/s` : 'Measuring rate…'}</span>}
					{migration.state === 'running' && migration.etaSeconds !== null && <span>· about {formatEta(migration.etaSeconds)} left</span>}
					{migration.failedBlobs > 0 && <span className="danger-text">{formatNumber(migration.failedBlobs)} failed {migration.failedBlobs === 1 ? 'blob' : 'blobs'}</span>}
				</span>
				{migration.lastError && <div className="danger-text break">{migration.lastError}</div>}
			</div>
			{cancelling && (
				<ConfirmDialog
					title="Cancel migration"
					confirmLabel="Cancel migration"
					message={<>Cancel the migration from <strong>{migration.sourceName}</strong> to <strong>{migration.targetName}</strong>? The blobs moved so far stay in {migration.targetName},
						the others stay in {migration.sourceName}, which gets its state from before the migration back.</>}
					onConfirm={async () => {
						await api.controlStorageMigration(migration.id, 'cancel');
						notify('Migration cancelled');
						onChanged();
					}}
					onClose={() => setCancelling(false)}
				/>
			)}
		</div>
	);
}

function Progress({label, done, total, ended, format}: { label: string; done: number; total: number; ended: boolean; format: (value: number) => string }) {
	const share = total > 0 ? Math.min(100, (done / total) * 100) : ended ? 100 : 0;
	return (
		<div className="storage-space">
			<span className="small"><span className="muted">{label}</span> <strong>{format(done)}</strong> <span className="muted">of {format(total)} ({Math.floor(share)} %)</span></span>
			<div className="meter" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(share)} aria-label={`${label} moved`}>
				<span style={{width: `${share}%`, background: 'var(--accent)'}}/>
			</div>
		</div>
	);
}

function formatEta(seconds: number): string {
	if (seconds < 60) {
		return `${Math.max(1, Math.round(seconds))} s`;
	}
	if (seconds < 3600) {
		return `${Math.round(seconds / 60)} min`;
	}
	const hours = Math.floor(seconds / 3600);
	return hours < 48 ? `${hours} h ${Math.round((seconds % 3600) / 60)} min` : `${Math.round(hours / 24)} days`;
}

/**
 * The local directory of uploads in progress and downloaded remote blobs, it can be cleared of files older than a minimum age.
 */
function TemporaryDirectory() {
	const {notify} = useSession();
	const temp = useAsync(() => api.temporaryFiles(), []);
	const [minAge, setMinAge] = useState('');
	const [confirming, setConfirming] = useState(false);
	const [result, setResult] = useState<TemporaryFilesCleared | null>(null);
	const lowest = temp.data?.clearMinAgeMinutes ?? 1;
	useEffect(() => {
		if (temp.data) {
			setMinAge(current => current === '' || Number(current) < temp.data!.clearMinAgeMinutes ? String(temp.data!.clearMinAgeMinutes) : current);
		}
	}, [temp.data]);
	const parsed = Number(minAge);
	const valid = Number.isInteger(parsed) && parsed >= lowest && parsed <= MAX_CLEAR_AGE;

	return (
		<Card title="Temporary directory" actions={<Button small variant="ghost" onClick={temp.reload} disabled={temp.loading}>Refresh</Button>}>
			<p className="muted small card-intro">
				Always local, set with <code>ARTIFACTORY_TEMP_PATH</code>. Holds uploads in progress and blobs of remote locations while they are read, files left behind by a crash can be cleared here.
			</p>
			{temp.error && <ErrorBox error={temp.error} onRetry={temp.reload}/>}
			{!temp.data ? (!temp.error && <Spinner rows={2}/>) : (
				<div className="stack">
					<dl className="details">
						<dt>Path</dt>
						<dd><code className="break">{temp.data.path}</code></dd>
						<dt>Files</dt>
						<dd>{formatNumber(temp.data.files)} <span className="muted">({formatBytes(temp.data.bytes)})</span></dd>
						<dt>Oldest file</dt>
						<dd title={formatDate(temp.data.oldest)}>{temp.data.oldest ? formatRelative(temp.data.oldest) : <span className="faint">None</span>}</dd>
						<dt>In use</dt>
						<dd>{formatNumber(temp.data.retained)} <span className="muted">{temp.data.retained === 1 ? 'file' : 'files'} of open OCI upload sessions, never cleared</span></dd>
					</dl>
					<form className="inline-form" onSubmit={event => {
						event.preventDefault();
						if (valid) {
							setConfirming(true);
						}
					}}>
						<label className="cell-inline small">
							Clear files older than
							<input type="number" min={lowest} max={MAX_CLEAR_AGE} step={1} value={minAge} onChange={event => setMinAge(event.target.value)} className="input-number" aria-label="Minimum age in minutes"/>
							minutes
						</label>
						<Button small variant="danger" type="submit" disabled={!valid || temp.data.files === 0}><Icon name="trash" size={14}/>Clear</Button>
						<span className="muted small">At least {lowest} minutes, younger files may belong to uploads in progress, at most {formatNumber(MAX_CLEAR_AGE)} (a year).</span>
					</form>
					{result && (
						<div className="notice small">
							Deleted {formatNumber(result.deletedFiles)} {result.deletedFiles === 1 ? 'file' : 'files'} ({formatBytes(result.deletedBytes)}) older than {result.minAgeMinutes} minutes
							{result.skippedFiles > 0 && `, skipped ${formatNumber(result.skippedFiles)} younger or in use`}.
						</div>
					)}
				</div>
			)}
			{confirming && (
				<ConfirmDialog
					title="Clear temporary directory"
					confirmLabel="Clear"
					message={<>Delete the temporary files not modified for at least <strong>{parsed} minutes</strong>? Files of open OCI upload sessions are kept.</>}
					onConfirm={async () => {
						const cleared = await api.clearTemporaryFiles(parsed);
						setResult(cleared);
						notify(`Deleted ${formatNumber(cleared.deletedFiles)} temporary ${cleared.deletedFiles === 1 ? 'file' : 'files'}`);
						temp.reload();
					}}
					onClose={() => setConfirming(false)}
				/>
			)}
		</Card>
	);
}
