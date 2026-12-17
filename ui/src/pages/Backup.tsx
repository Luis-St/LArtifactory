import {type FormEvent, useEffect, useRef, useState} from 'react';
import {api, downloadBackup, uploadBackup} from '../api';
import {Icon} from '../components/icons';
import {Select} from '../components/Select';
import {SettingsCard} from '../components/settings';
import {Badge, Button, Card, ConfirmDialog, Empty, ErrorBox, errorText, Field, Modal, PageHeader, Segmented, Spinner, Toggle, TypeBadge} from '../components/ui';
import {formatBytes, formatDate, formatNumber, formatRelative} from '../format';
import {type Async, useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import type {Backup as Archive, BackupKind, BackupList, BackupStatus, ImportReport, Job, Setting} from '../types';

/** The group of the settings of scheduled backups. */
const GROUP = 'Backup';
/** The shortest passphrase the server accepts. */
const MIN_PASSPHRASE = 12;

type Conflict = 'skip' | 'rename' | 'replace';

const CONFLICTS: { value: Conflict; label: string; hint: string }[] = [
	{value: 'skip', label: 'Skip', hint: 'keep the existing repository'},
	{value: 'rename', label: 'Rename', hint: 'import as name-imported'},
	{value: 'replace', label: 'Replace', hint: 'same type and class only'},
];

const STATUS: Record<BackupStatus, { label: string; tone: 'neutral' | 'success' | 'danger' | 'accent' }> = {
	queued: {label: 'queued', tone: 'neutral'},
	running: {label: 'running', tone: 'accent'},
	completed: {label: 'completed', tone: 'success'},
	failed: {label: 'failed', tone: 'danger'},
};

function busy(archive: Archive): boolean {
	const running = (status: BackupStatus | undefined) => status === 'queued' || status === 'running';
	return running(archive.status) || running(archive.lastImport?.status);
}

function contents(archive: Archive): string {
	const kind = archive.manifest?.kind ?? archive.kind;
	if (kind === 'full') {
		return 'Full instance';
	}
	const names = archive.manifest?.repositories.map(repository => repository.name) ?? archive.repositories;
	if (kind === null || names.length === 0) {
		return 'Encrypted archive';
	}
	return names.length <= 3 ? names.join(', ') : `${names.slice(0, 3).join(', ')} and ${names.length - 3} more`;
}

function Progress({progress}: { progress: NonNullable<Archive['progress']> }) {
	const fraction = progress.total > 0 ? progress.done / progress.total : 0;
	return (
		<div className="backup-progress" title={`${formatBytes(progress.done)} of ${formatBytes(progress.total)}`}>
			<div className="upload-progress" role="progressbar" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(fraction * 100)}>
				<span style={{width: `${Math.max(2, Math.round(fraction * 100))}%`}}/>
			</div>
			<span className="muted small">{progress.phase} · {Math.round(fraction * 100)} %</span>
		</div>
	);
}

/**
 * Backups of the whole instance or of repositories, the archives of the backup directory with their imports and the scheduled backups, administrators only.
 */
export function Backup() {
	const list = useAsync(() => api.backups(), []);
	const running = (list.data?.archives ?? []).some(busy);
	// Exports and imports run in the background, the list is refreshed until they ended
	useEffect(() => {
		if (!running) {
			return;
		}
		const timer = setInterval(list.reload, 1500);
		return () => clearInterval(timer);
	}, [running, list.reload]);

	return (
		<>
			<PageHeader
				title="Backup"
				subtitle="Archives of the whole instance or of selected repositories, written into the backup directory of the server, downloaded, uploaded and imported again."
			/>
			<div className="stack">
				<CreateBackup onCreated={list.reload}/>
				<Archives list={list}/>
				<Scheduled scheduledEncrypted={list.data?.scheduledEncrypted ?? false} directory={list.data?.directory} onStarted={list.reload}/>
			</div>
		</>
	);
}

function CreateBackup({onCreated}: { onCreated: () => void }) {
	const {notify} = useSession();
	const repositories = useAsync(() => api.repositories(), []);
	const [kind, setKind] = useState<BackupKind>('full');
	const [selected, setSelected] = useState<string[]>([]);
	const [includeAudit, setIncludeAudit] = useState(true);
	const [includeStatistics, setIncludeStatistics] = useState(true);
	const [includeCache, setIncludeCache] = useState(false);
	const [includeGrants, setIncludeGrants] = useState(true);
	const [passphrase, setPassphrase] = useState('');
	const [repeated, setRepeated] = useState('');
	const [unencrypted, setUnencrypted] = useState(false);
	const [working, setWorking] = useState(false);
	const [error, setError] = useState<string>();
	const toggle = (name: string) => setSelected(current => current.includes(name) ? current.filter(other => other !== name) : [...current, name]);
	const problem = passphrase !== '' && passphrase.length < MIN_PASSPHRASE ? `The passphrase needs at least ${MIN_PASSPHRASE} characters`
		: passphrase !== repeated ? 'The passphrases differ' : kind === 'repositories' && selected.length === 0 ? 'Select at least one repository'
			: kind === 'full' && passphrase === '' && !unencrypted ? 'Enter a passphrase or confirm a full backup without encryption' : undefined;

	const submit = async (event: FormEvent) => {
		event.preventDefault();
		if (problem) {
			setError(problem);
			return;
		}
		setWorking(true);
		setError(undefined);
		try {
			await api.createBackup({kind, repositories: kind === 'repositories' ? selected : undefined, includeAudit, includeStatistics, includeCache, includeGrants, passphrase: passphrase || undefined,
				confirmUnencrypted: kind === 'full' && passphrase === '' ? unencrypted : undefined});
			notify('Backup started');
			setPassphrase('');
			setRepeated('');
			onCreated();
		} catch (e) {
			setError(errorText(e));
		} finally {
			setWorking(false);
		}
	};

	return (
		<Card title="Create a backup">
			<form className="form" onSubmit={submit}>
				<Segmented<BackupKind> label="Contents" value={kind} onChange={setKind} options={[
					{id: 'full', label: 'Full instance'},
					{id: 'repositories', label: 'Selected repositories'},
				]}/>
				{kind === 'full' ? (
					<p className="muted small">
						Repositories with their settings and content, users, groups, grants, token hashes, webhooks, settings, trusted keys, the generated signing keys and the password pepper.
						Sessions, the remote metadata cache and the signature, integrity and vulnerability results are left out, they are created again.
					</p>
				) : (
					<Field group label="Repositories" hint="Their settings and content, a virtual repository with the names of its members">
						{!repositories.data ? <Spinner rows={1}/> : repositories.data.length === 0 ? <span className="muted small">No repositories yet</span> : (
							<div className="checkbox-list backup-repositories">
								{repositories.data.map(repository => (
									<label key={repository.name}>
										<input type="checkbox" checked={selected.includes(repository.name)} onChange={() => toggle(repository.name)}/>
										<span className="ellipsis">{repository.name}</span>
										<TypeBadge type={repository.type}/>
										{repository.kind !== 'LOCAL' && <Badge tone="accent">{repository.kind.toLowerCase()}</Badge>}
									</label>
								))}
							</div>
						)}
					</Field>
				)}
				{kind === 'full' && <Toggle checked={includeAudit} onChange={setIncludeAudit} label="Audit log" description="Can be large, the instance runs without it"/>}
				<Toggle checked={includeStatistics} onChange={setIncludeStatistics} label="Download statistics"/>
				<Toggle checked={includeCache} onChange={setIncludeCache} label="Cached content of remote repositories" description="Can be fetched from the upstream again"/>
				{kind === 'repositories' && <Toggle checked={includeGrants} onChange={setIncludeGrants} label="Grants" description="Imported for the users and groups that exist on the importing server"/>}
				<div className="form-row">
					<Field label="Passphrase" hint={`Encrypts the archive with AES-256-GCM, at least ${MIN_PASSPHRASE} characters, it can not be recovered`}>
						<input type="password" value={passphrase} onChange={event => setPassphrase(event.target.value)} autoComplete="new-password"/>
					</Field>
					<Field label="Repeat the passphrase">
						<input type="password" value={repeated} onChange={event => setRepeated(event.target.value)} autoComplete="new-password"/>
					</Field>
				</div>
				{kind === 'full' && passphrase === '' && (
					<>
						<p className="warning-text small">A full backup holds every secret of the instance, including the password pepper and the upstream passwords. Without a passphrase, protect the archive like the server itself.</p>
						<label className="checkbox-inline">
							<input type="checkbox" checked={unencrypted} onChange={event => setUnencrypted(event.target.checked)}/>
							<span>Write the full backup without encryption</span>
						</label>
					</>
				)}
				{error && <ErrorBox error={error}/>}
				<div><Button variant="primary" type="submit" disabled={working}><Icon name="backup" size={16}/>{working ? 'Starting…' : 'Start backup'}</Button></div>
			</form>
		</Card>
	);
}

function Archives({list}: { list: Async<BackupList> }) {
	const {notify} = useSession();
	const input = useRef<HTMLInputElement>(null);
	const [uploading, setUploading] = useState<number>();
	const [importing, setImporting] = useState<Archive>();
	const [report, setReport] = useState<Archive>();
	const [deleting, setDeleting] = useState<Archive>();

	const upload = async (file: File) => {
		setUploading(0);
		try {
			await uploadBackup(file, setUploading);
			notify(`${file.name} uploaded`);
			list.reload();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setUploading(undefined);
		}
	};
	const download = async (archive: Archive) => {
		try {
			await downloadBackup(archive);
		} catch (e) {
			notify(errorText(e), 'error');
		}
	};

	return (
		<Card title="Archives" actions={
			<>
				<input ref={input} type="file" hidden onChange={event => {
					const file = event.target.files?.[0];
					event.target.value = '';
					if (file) {
						upload(file);
					}
				}}/>
				<Button small onClick={() => input.current?.click()} disabled={uploading !== undefined}><Icon name="upload" size={14}/>{uploading !== undefined ? `Uploading ${Math.round(uploading * 100)} %` : 'Upload archive'}</Button>
			</>
		}>
			{list.data && <p className="muted small card-intro">Stored in <code>{list.data.directory}</code> on the server. Uploads are limited by the free disk space, not by the maximum upload size of artifacts.</p>}
			{list.error && <ErrorBox error={list.error} onRetry={list.reload}/>}
			{!list.data ? (!list.error && <Spinner rows={2}/>) : list.data.archives.length === 0 ? (
				<Empty title="No archives">Create a backup above, upload an archive of another server or enable the scheduled backup.</Empty>
			) : (
				<div className="table-wrap">
					<table className="table">
						<thead>
						<tr>
							<th>Archive</th>
							<th>Size</th>
							<th>Status</th>
							<th>Last import</th>
							<th/>
						</tr>
						</thead>
						<tbody>
						{list.data.archives.map(archive => (
							<tr key={archive.id}>
								<td>
									<div className="cell-inline">
										<strong>{contents(archive)}</strong>
										{archive.origin === 'schedule' && <Badge>scheduled</Badge>}
										{archive.origin === 'upload' && <Badge>uploaded</Badge>}
										{archive.encrypted && <Badge tone="accent" title="Encrypted with a passphrase">encrypted</Badge>}
									</div>
									<div className="muted small" title={formatDate(archive.createdAt)}>
										{formatRelative(archive.createdAt)}{archive.createdBy && archive.createdBy !== 'schedule' ? ` by ${archive.createdBy}` : ''}{archive.manifest ? ` · server ${archive.manifest.serverVersion}` : ''}
									</div>
								</td>
								<td className="nowrap">{archive.status === 'completed' ? formatBytes(archive.size) : ''}</td>
								<td>
									<Badge tone={STATUS[archive.status].tone}>{STATUS[archive.status].label}</Badge>
									{archive.status !== 'completed' && archive.progress && <Progress progress={archive.progress}/>}
									{archive.error && <div className="danger-text small">{archive.error}</div>}
									{archive.warnings.length > 0 && <div className="warning-text small">{archive.warnings.length === 1 ? archive.warnings[0] : `${archive.warnings.length} warnings`}</div>}
								</td>
								<td>
									{archive.lastImport && (
										<>
											<button type="button" className="link" onClick={() => setReport(archive)}>
												<Badge tone={STATUS[archive.lastImport.status].tone}>{archive.lastImport.mode === 'full' ? 'restore' : 'import'} {STATUS[archive.lastImport.status].label}</Badge>
											</button>
											{archive.status === 'completed' && archive.progress && <Progress progress={archive.progress}/>}
											<div className="muted small">{formatRelative(archive.lastImport.startedAt)} by {archive.lastImport.startedBy}</div>
										</>
									)}
								</td>
								<td className="actions nowrap">
									<Button small variant="ghost" disabled={archive.status !== 'completed'} onClick={() => download(archive)} title="Download the archive"><Icon name="download" size={14}/>Download</Button>
									<Button small variant="ghost" disabled={archive.status !== 'completed' || busy(archive)} onClick={() => setImporting(archive)}>Import</Button>
									<Button small variant="ghost" className="danger-text" disabled={busy(archive)} onClick={() => setDeleting(archive)}>Delete</Button>
								</td>
							</tr>
						))}
						</tbody>
					</table>
				</div>
			)}
			{importing && <ImportDialog archive={importing} onClose={() => setImporting(undefined)} onStarted={list.reload}/>}
			{report?.lastImport && <ReportDialog archive={report} report={report.lastImport} onClose={() => setReport(undefined)}/>}
			{deleting && (
				<ConfirmDialog
					title="Delete archive"
					message={<>Delete the archive <strong>{deleting.fileName}</strong> from the backup directory? A copy that was downloaded stays usable.</>}
					onConfirm={async () => {
						await api.deleteBackup(deleting.id);
						notify('Archive deleted');
						list.reload();
					}}
					onClose={() => setDeleting(undefined)}
				/>
			)}
		</Card>
	);
}

/**
 * The subjects typed for an archive without a list of subjects, separated by commas or whitespace.
 */
function parseSubjects(text: string): string[] {
	return [...new Set(text.split(/[\s,]+/).map(subject => subject.trim()).filter(subject => subject !== ''))];
}

function ImportDialog({archive: initial, onClose, onStarted}: { archive: Archive; onClose: () => void; onStarted: () => void }) {
	const {notify} = useSession();
	const [archive, setArchive] = useState(initial);
	const manifest = archive.manifest;
	const [passphrase, setPassphrase] = useState('');
	const [mode, setMode] = useState<BackupKind>('repositories');
	const [selected, setSelected] = useState<string[]>(() => manifest?.repositories.map(repository => repository.name) ?? []);
	const [conflict, setConflict] = useState<Conflict>('skip');
	const [includeGrants, setIncludeGrants] = useState(true);
	const [grantSubjects, setGrantSubjects] = useState<string[]>([]);
	// An archive of an older server lists no subjects, they are typed by hand as user:<name> or group:<name>
	const [typedSubjects, setTypedSubjects] = useState('');
	const listedSubjects = manifest?.grantSubjects ?? [];
	const [confirm, setConfirm] = useState(false);
	const [working, setWorking] = useState(false);
	const [error, setError] = useState<string>();
	const full = manifest?.kind === 'full';
	const toggle = (name: string) => setSelected(current => current.includes(name) ? current.filter(other => other !== name) : [...current, name]);

	const inspect = async () => {
		setWorking(true);
		setError(undefined);
		try {
			const inspected = await api.inspectBackup(archive.id, passphrase);
			setArchive(inspected);
			setSelected(inspected.manifest?.repositories.map(repository => repository.name) ?? []);
		} catch (e) {
			setError(errorText(e));
		} finally {
			setWorking(false);
		}
	};
	const start = async () => {
		setWorking(true);
		setError(undefined);
		try {
			await api.importBackup(archive.id, mode === 'full'
				? {mode, confirm, passphrase: passphrase || undefined}
				: {mode, repositories: selected, conflict, includeGrants, grantSubjects: !includeGrants ? [] : listedSubjects.length > 0 ? grantSubjects : parseSubjects(typedSubjects),
					passphrase: passphrase || undefined});
			notify(mode === 'full' ? 'Restore started' : 'Import started');
			onStarted();
			onClose();
		} catch (e) {
			setError(errorText(e));
			setWorking(false);
		}
	};

	return (
		<Modal wide title={full ? 'Import full backup' : 'Import archive'} onClose={onClose} footer={
			<>
				<Button onClick={onClose} disabled={working}>Cancel</Button>
				<Button variant={mode === 'full' ? 'danger' : 'primary'} onClick={start} disabled={working || !manifest || (mode === 'repositories' && selected.length === 0)}>
					{working ? 'Starting…' : mode === 'full' ? 'Restore the instance' : 'Import repositories'}
				</Button>
			</>
		}>
			<div className="form">
				{archive.encrypted && (
					<div className="form-row">
						<Field label="Passphrase" hint="Only used for this import, it is not stored">
							<input type="password" value={passphrase} onChange={event => setPassphrase(event.target.value)} autoComplete="off"/>
						</Field>
						{!manifest && <div className="backup-inspect"><Button onClick={inspect} disabled={working || passphrase === ''}>Read contents</Button></div>}
					</div>
				)}
				{!manifest ? <p className="muted small">The archive is encrypted, enter its passphrase to see its repositories.</p> : (
					<>
						<p className="muted small">
							Written by server {manifest.serverVersion} (schema {manifest.schemaVersion}) {formatRelative(manifest.createdAt)}, {formatNumber(manifest.blobs)} blobs with {formatBytes(manifest.blobBytes)}.
						</p>
						{full && (
							<Segmented<BackupKind> label="Import" value={mode} onChange={setMode} options={[
								{id: 'repositories', label: 'Repositories'},
								{id: 'full', label: 'Restore the instance'},
							]}/>
						)}
						{mode === 'full' ? (
							<>
								<p className="warning-text small">
									A restore replaces every repository, user, group, grant, token, webhook and setting of this instance with the backup, and everybody signs in again with the restored accounts.
									It is meant for an empty instance, one that holds more than its initial administrator is only replaced with the confirmation.
								</p>
								<label className="checkbox-inline">
									<input type="checkbox" checked={confirm} onChange={event => setConfirm(event.target.checked)}/>
									<span>Replace this instance if it is not empty</span>
								</label>
							</>
						) : (
							<>
								<Field group label="Repositories">
									<div className="checkbox-list backup-repositories">
										{manifest.repositories.map(repository => (
											<label key={repository.name}>
												<input type="checkbox" checked={selected.includes(repository.name)} onChange={() => toggle(repository.name)}/>
												<span className="ellipsis">{repository.name}</span>
												<TypeBadge type={repository.type}/>
												{repository.kind !== 'LOCAL' && <Badge tone="accent">{repository.kind.toLowerCase()}</Badge>}
											</label>
										))}
									</div>
								</Field>
								<Field group label="Existing names" hint={CONFLICTS.find(option => option.value === conflict)?.hint}>
									<Select<Conflict> label="Existing names" value={conflict} onChange={setConflict} options={CONFLICTS.map(option => ({value: option.value, label: option.label, hint: option.hint}))}/>
								</Field>
								<Toggle checked={includeGrants} onChange={setIncludeGrants} label="Grants" description="Only for the users and groups selected below, a name of another server may belong to someone else here"/>
								{includeGrants && listedSubjects.length === 0 && (
									<Field label="Grant to" hint="The archive lists no users and groups, an archive of an older server. Enter them as user:<name> or group:<name>, separated by commas or spaces, the import report names the skipped ones">
										<input type="text" value={typedSubjects} onChange={event => setTypedSubjects(event.target.value)} placeholder="user:alice, group:developers" autoComplete="off"/>
									</Field>
								)}
								{includeGrants && listedSubjects.length > 0 && (
									<Field group label="Grant to">
										<div className="checkbox-list">
											{listedSubjects.map(subject => (
												<label key={subject}>
													<input type="checkbox" checked={grantSubjects.includes(subject)}
														onChange={() => setGrantSubjects(current => current.includes(subject) ? current.filter(other => other !== subject) : [...current, subject])}/>
													<span className="ellipsis">{subject}</span>
												</label>
											))}
										</div>
									</Field>
								)}
							</>
						)}
					</>
				)}
				{error && <ErrorBox error={error}/>}
			</div>
		</Modal>
	);
}

const ACTIONS: Record<ImportReport['repositories'][number]['action'], 'success' | 'accent' | 'neutral' | 'warning'> = {
	created: 'success',
	replaced: 'accent',
	renamed: 'accent',
	skipped: 'warning',
};

function ReportDialog({archive, report, onClose}: { archive: Archive; report: ImportReport; onClose: () => void }) {
	const rows = Object.entries(report.rows).filter(([, count]) => count > 0);
	return (
		<Modal wide title={report.mode === 'full' ? 'Restore report' : 'Import report'} onClose={onClose} footer={<Button onClick={onClose}>Close</Button>}>
			<div className="stack">
				<div className="cell-inline">
					<Badge tone={STATUS[report.status].tone}>{STATUS[report.status].label}</Badge>
					<span className="muted small">
						{contents(archive)}, started {formatDate(report.startedAt)} by {report.startedBy}{report.finishedAt ? `, ended ${formatRelative(report.finishedAt)}` : ''}{report.conflict ? `, existing names: ${report.conflict}` : ''}
					</span>
				</div>
				{report.error && <ErrorBox error={report.error}/>}
				{report.repositories.length > 0 && (
					<div className="table-wrap">
						<table className="table">
							<thead>
							<tr>
								<th>Repository</th>
								<th>Result</th>
								<th>Imported as</th>
							</tr>
							</thead>
							<tbody>
							{report.repositories.map(repository => (
								<tr key={repository.name}>
									<td className="name">{repository.name}</td>
									<td>
										<Badge tone={ACTIONS[repository.action]}>{repository.action}</Badge>
										{repository.reason && <div className="muted small">{repository.reason}</div>}
									</td>
									<td>{repository.target ?? ''}</td>
								</tr>
							))}
							</tbody>
						</table>
					</div>
				)}
				{report.status === 'completed' && (
					<p className="muted small">
						{formatNumber(report.blobs)} blobs stored, {formatNumber(report.blobsPresent)} already present and verified. Rows: {rows.length === 0 ? 'none' : rows.map(([table, count]) => `${table} ${formatNumber(count)}`).join(', ')}.
					</p>
				)}
				{report.warnings.length > 0 && (
					<div>
						<strong className="small">Warnings</strong>
						<ul className="small backup-warnings">
							{report.warnings.map((warning, index) => <li key={index}>{warning}</li>)}
						</ul>
					</div>
				)}
			</div>
		</Modal>
	);
}

function Scheduled({scheduledEncrypted, directory, onStarted}: { scheduledEncrypted: boolean; directory?: string; onStarted: () => void }) {
	const {notify} = useSession();
	const settings = useAsync(() => api.settings(), []);
	const jobs = useAsync(() => api.jobs(), []);
	const [current, setCurrent] = useState<Setting[]>();
	const [working, setWorking] = useState(false);
	useEffect(() => setCurrent(settings.data), [settings.data]);
	const job: Job | undefined = jobs.data?.find(candidate => candidate.name === 'backup');
	const run = job?.lastRun;

	const update = async (changes: Record<string, boolean | number>, message: string) => {
		setWorking(true);
		try {
			await api.updateSettings(changes);
			notify(message);
			jobs.reload();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setWorking(false);
		}
	};

	return (
		<SettingsCard title="Scheduled backups" settings={(current ?? []).filter(setting => setting.group === GROUP)} onSave={async changes => {
			setCurrent(await api.updateSettings(changes));
			notify('Settings saved');
		}}>
			<p className="muted small">
				The job writes a backup into {directory ? <code>{directory}</code> : 'the backup directory'} in its interval and deletes the oldest scheduled backups beyond the kept number.
				{scheduledEncrypted ? ' Scheduled backups are encrypted with ARTIFACTORY_BACKUP_PASSPHRASE.' : ' Set ARTIFACTORY_BACKUP_PASSPHRASE to encrypt them.'}
			</p>
			{(settings.error || jobs.error) && <ErrorBox error={(settings.error ?? jobs.error)!}/>}
			{!job ? <Spinner rows={1}/> : (
				<div className="job-controls">
					<Toggle checked={job.enabled} onChange={value => update({[job.enabledSetting]: value}, `Scheduled backups ${value ? 'enabled' : 'disabled'}`)} label="Enabled" disabled={working}/>
					<span className="muted small">
						Every {formatNumber(job.intervalMinutes)} minutes, changed in the <a className="link" href={href('settings', 'jobs')}>scheduled jobs</a> · {job.runningSince ? `running since ${formatRelative(job.runningSince)}` : job.nextRunAt ? `next run ${formatRelative(job.nextRunAt)}` : 'not scheduled'}
						{run && ` · last run ${run.success ? 'succeeded' : 'failed'} ${formatRelative(run.finishedAt)}`}
					</span>
					<Button small type="button" disabled={working || job.runningSince !== null} onClick={async () => {
						setWorking(true);
						try {
							await api.runJob(job.name);
							notify('Scheduled backup started');
							jobs.reload();
							// The run queues its archive right away, the list shows it with its progress
							setTimeout(onStarted, 300);
						} catch (e) {
							notify(errorText(e), 'error');
						} finally {
							setWorking(false);
						}
					}}><Icon name="play" size={14}/>Run now</Button>
				</div>
			)}
			{run && !run.success && run.error && <div className="danger-text small">{run.error}</div>}
		</SettingsCard>
	);
}
