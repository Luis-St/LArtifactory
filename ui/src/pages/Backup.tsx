import {type FormEvent, type ReactNode, useEffect, useRef, useState} from 'react';
import {api, downloadBackup, uploadBackup} from '../api';
import {Icon} from '../components/icons';
import {JobSection, useJobs} from '../components/jobs';
import {Select} from '../components/Select';
import {SettingsCard} from '../components/settings';
import {Badge, Button, Card, ConfirmDialog, Empty, ErrorBox, errorText, Field, Menu, Modal, PageHeader, Segmented, Spinner, Toggle, Tooltip, TypeBadge} from '../components/ui';
import {formatBytes, formatDate, formatNumber, formatRelative} from '../format';
import {type Async, useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import type {Backup as Archive, BackupEstimate, BackupKind, BackupList, BackupStatus, ImportReport, PassphraseChoice, Setting, SettingValue} from '../types';
import {repositoryRef} from '../types';

/** The group of the settings of scheduled backups. */
const GROUP = 'Backup';
/** The setting with the repositories of scheduled backups, comma separated, empty for a full backup. */
const REPOSITORIES_SETTING = 'backup.repositories';
/** The setting with the number of scheduled archives kept. */
const KEEP_SETTING = 'backup.keep';
const JOB = 'backup';
/** The shortest passphrase the server accepts. */
const MIN_PASSPHRASE = 12;
const SERVER_PASSPHRASE = 'ARTIFACTORY_BACKUP_PASSPHRASE';
/** The word typed to confirm a restore of the whole instance. */
const RESTORE_WORD = 'restore';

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

function running(status: BackupStatus | undefined): boolean {
	return status === 'queued' || status === 'running';
}

function busy(archive: Archive): boolean {
	return running(archive.status) || running(archive.lastImport?.status) || running(archive.lastVerify?.status);
}

function contents(archive: Archive): string {
	const kind = archive.manifest?.kind ?? archive.kind;
	if (kind === 'full') {
		return 'Full instance';
	}
	const names = archive.manifest?.repositories.map(repositoryRef) ?? archive.repositories;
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
 * The archives of the backup directory, reloaded while an export, an import or a verification runs in the background.
 */
function useBackups(): Async<BackupList> {
	const list = useAsync(() => api.backups(), []);
	const active = (list.data?.archives ?? []).some(busy);
	useEffect(() => {
		if (!active) {
			return;
		}
		const timer = setInterval(list.reload, 1500);
		return () => clearInterval(timer);
	}, [active, list.reload]);
	return list;
}

const BACKUP_CRUMB = {label: 'Backup', href: href('backup')};

/**
 * Backups started by hand and their archives, administrators only.
 */
export function BackupManual() {
	const list = useBackups();
	const [creating, setCreating] = useState(false);
	return (
		<>
			<PageHeader title="Manual backups" crumbs={[BACKUP_CRUMB, {label: 'Manual'}]}
						actions={<Button variant="primary" onClick={() => setCreating(true)}><Icon name="plus" size={16}/>New backup</Button>}/>
			<Archives list={list} origins={['export']} title="Archives" empty="No manual backups yet"/>
			{creating && <CreateDialog serverPassphrase={list.data?.scheduledEncrypted ?? false} onClose={() => setCreating(false)} onCreated={() => {
				setCreating(false);
				list.reload();
			}}/>}
		</>
	);
}

/**
 * Uploads archives and imports any archive of the backup directory, administrators only.
 */
export function BackupImport() {
	const list = useBackups();
	return (
		<>
			<PageHeader title="Import" crumbs={[BACKUP_CRUMB, {label: 'Import'}]}/>
			<Archives list={list} title="All archives" empty="No archives, upload one" upload imports/>
		</>
	);
}

/**
 * The scheduled backup job with its settings and archives, administrators only.
 */
export function BackupAutomatic() {
	const list = useBackups();
	const jobs = useJobs();
	const {notify} = useSession();
	const settings = useAsync(() => api.settings(), []);
	const [current, setCurrent] = useState<Setting[]>();
	useEffect(() => setCurrent(settings.data), [settings.data]);
	const job = jobs.data?.find(candidate => candidate.name === JOB);
	const {reload: reloadList} = list;
	// A run writes an archive, the list is loaded again once the run ended
	useEffect(() => {
		if (job?.lastRun) {
			reloadList();
		}
	}, [job?.lastRun?.finishedAt, reloadList]);
	const value = (key: string) => current?.find(setting => setting.key === key)?.value;
	const repositories = String(value(REPOSITORIES_SETTING) ?? '').split(',').map(name => name.trim()).filter(Boolean);
	const keep = value(KEEP_SETTING);
	const last = (list.data?.archives ?? []).filter(archive => archive.origin === 'schedule').sort((a, b) => b.createdAt.localeCompare(a.createdAt))[0];
	return (
		<>
			<PageHeader title="Automatic backups" crumbs={[BACKUP_CRUMB, {label: 'Automatic'}]}/>
			<div className="stack">
				{list.data && !list.data.scheduledEncrypted && (
					<div className="notice notice-warning small">
						Scheduled backups are <strong>not encrypted</strong>. A full backup carries every secret of the instance, set <code>{SERVER_PASSPHRASE}</code> to encrypt them.
					</div>
				)}
				{jobs.error && <ErrorBox error={jobs.error} onRetry={jobs.reload}/>}
				{!job ? !jobs.error && <Spinner rows={2}/> : (
					<JobSection job={job} onChanged={jobs.reload} disabledHint="No archive is written on a schedule."
								description="Writes an archive into the backup directory and deletes the oldest scheduled archives beyond the number to keep." facts={[
						{
							label: 'Next backup',
							value: job.runningSince ? 'Running now' : job.enabled && job.nextRunAt ? <span title={formatDate(job.nextRunAt)}>{formatRelative(job.nextRunAt)}</span> : <span className="muted">Not scheduled</span>,
						},
						{label: 'Contents', value: !current ? '…' : repositories.length === 0 ? 'Full instance' : repositories.length <= 3 ? repositories.join(', ') : `${repositories.length} repositories`},
						{label: 'Kept archives', value: typeof keep === 'number' ? `The newest ${formatNumber(keep)}` : '…'},
						{label: 'Encryption', value: !list.data ? '…' : list.data.scheduledEncrypted ? <Badge tone="accent">encrypted</Badge> : <Badge tone="warning">not encrypted</Badge>},
						{
							label: 'Last archive',
							value: !list.data ? '…' : !last ? <span className="muted">None yet</span> : (
								<span className="cell-inline">
									<span title={formatDate(last.createdAt)}>{formatRelative(last.finishedAt ?? last.createdAt)}</span>
									{last.status === 'completed' ? <span className="muted">{formatBytes(last.size)}</span> : <Badge tone={STATUS[last.status].tone}>{STATUS[last.status].label}</Badge>}
								</span>
							),
						},
					]}/>
				)}
				{settings.error ? <ErrorBox error={settings.error} onRetry={settings.reload}/> : !current ? <Spinner rows={3}/> : (
					<SettingsCard title="Contents" settings={current.filter(setting => setting.group === GROUP)}
								  inputs={{[REPOSITORIES_SETTING]: (value, onChange) => <RepositoryPicker value={value} onChange={onChange}/>}}
								  onSave={async changes => {
									  setCurrent(await api.updateSettings(changes));
									  notify('Settings saved');
								  }}/>
				)}
				<Archives list={list} origins={['schedule']} title="Scheduled archives" empty="No scheduled backups yet"/>
			</div>
		</>
	);
}

type PassphraseMode = 'server' | 'typed' | 'none';

function choice(mode: PassphraseMode, passphrase: string): PassphraseChoice {
	return mode === 'server' ? {useServerPassphrase: true} : mode === 'typed' && passphrase !== '' ? {passphrase} : {};
}

/**
 * The passphrase of an archive to open: typed, or the passphrase of the server, which is never shown.
 */
function OpenPassphrase({serverPassphrase, mode, onMode, passphrase, onPassphrase, action}: {
	serverPassphrase: boolean;
	mode: PassphraseMode;
	onMode: (mode: PassphraseMode) => void;
	passphrase: string;
	onPassphrase: (value: string) => void;
	action?: ReactNode;
}) {
	return (
		<>
			{serverPassphrase && (
				<Field group label="Passphrase">
					<Segmented<PassphraseMode> label="Passphrase" value={mode} onChange={onMode} options={[
						{id: 'server', label: 'Server passphrase'},
						{id: 'typed', label: 'Enter passphrase'},
					]}/>
				</Field>
			)}
			{mode === 'typed' ? (
				<div className="form-row">
					<Field label={serverPassphrase ? 'Passphrase of the archive' : 'Passphrase'}>
						<input type="password" value={passphrase} onChange={event => onPassphrase(event.target.value)} autoComplete="off"/>
					</Field>
					{action && <div className="backup-inspect">{action}</div>}
				</div>
			) : action && <div>{action}</div>}
		</>
	);
}

/**
 * The size of an export against the free space of the backup directory, refreshed while the selection changes.
 */
function useEstimate(kind: BackupKind, repositories: string[], includeCache: boolean): BackupEstimate | null {
	const [estimate, setEstimate] = useState<BackupEstimate | null>(null);
	const key = `${kind}|${repositories.join(',')}|${includeCache}`;
	useEffect(() => {
		if (kind === 'repositories' && repositories.length === 0) {
			setEstimate(null);
			return;
		}
		let active = true;
		const timer = setTimeout(() => api.estimateBackup({kind, repositories, includeCache}).then(value => active && setEstimate(value), () => active && setEstimate(null)), 250);
		return () => {
			active = false;
			clearTimeout(timer);
		};
	}, [key]);
	return estimate;
}

function CreateDialog({serverPassphrase, onClose, onCreated}: { serverPassphrase: boolean; onClose: () => void; onCreated: () => void }) {
	const {notify} = useSession();
	const repositories = useAsync(() => api.repositories(), []);
	const [kind, setKind] = useState<BackupKind>('full');
	const [selected, setSelected] = useState<string[]>([]);
	const [includeAudit, setIncludeAudit] = useState(true);
	const [includeStatistics, setIncludeStatistics] = useState(true);
	const [includeCache, setIncludeCache] = useState(false);
	const [includeGrants, setIncludeGrants] = useState(true);
	const [mode, setMode] = useState<PassphraseMode>(serverPassphrase ? 'server' : 'typed');
	const [passphrase, setPassphrase] = useState('');
	const [repeated, setRepeated] = useState('');
	const [unencrypted, setUnencrypted] = useState(false);
	const [working, setWorking] = useState(false);
	const [error, setError] = useState<string>();
	const estimate = useEstimate(kind, selected, includeCache);
	const fits = !estimate || estimate.blobBytes <= estimate.freeBytes;
	const toggle = (name: string) => setSelected(current => current.includes(name) ? current.filter(other => other !== name) : [...current, name]);
	const plain = mode === 'none' || (mode === 'typed' && passphrase === '');
	const problem = mode === 'typed' && passphrase !== '' && passphrase.length < MIN_PASSPHRASE ? `The passphrase needs at least ${MIN_PASSPHRASE} characters`
		: mode === 'typed' && passphrase !== repeated ? 'The passphrases differ' : kind === 'repositories' && selected.length === 0 ? 'Select at least one repository'
			: kind === 'full' && plain && !unencrypted ? 'Choose a passphrase or confirm a full backup without encryption' : undefined;

	const submit = async (event: FormEvent) => {
		event.preventDefault();
		if (problem) {
			setError(problem);
			return;
		}
		setWorking(true);
		setError(undefined);
		try {
			await api.createBackup({kind, repositories: kind === 'repositories' ? selected : undefined, includeAudit, includeStatistics, includeCache, includeGrants, ...choice(mode, passphrase),
				confirmUnencrypted: kind === 'full' && plain ? unencrypted : undefined});
			notify('Backup started');
			onCreated();
		} catch (e) {
			setError(errorText(e));
			setWorking(false);
		}
	};

	return (
		<Modal wide title="New backup" onClose={onClose}>
			<form className="form" onSubmit={submit}>
				<Segmented<BackupKind> label="Contents" value={kind} onChange={setKind} options={[
					{id: 'full', label: 'Full instance'},
					{id: 'repositories', label: 'Selected repositories'},
				]}/>
				{kind === 'repositories' && (
					<Field group label="Repositories">
						{!repositories.data ? <Spinner rows={1}/> : repositories.data.length === 0 ? <span className="muted small">No repositories yet</span> : (
							<div className="checkbox-list backup-repositories">
								{repositories.data.map(repository => (
									<label key={repositoryRef(repository)}>
										<input type="checkbox" checked={selected.includes(repositoryRef(repository))} onChange={() => toggle(repositoryRef(repository))}/>
										<span className="ellipsis">{repository.name}</span>
										<TypeBadge type={repository.type}/>
										{repository.kind !== 'LOCAL' && <Badge tone="accent">{repository.kind.toLowerCase()}</Badge>}
									</label>
								))}
							</div>
						)}
					</Field>
				)}
				{kind === 'full' && <Toggle checked={includeAudit} onChange={setIncludeAudit} label="Audit log"/>}
				<Toggle checked={includeStatistics} onChange={setIncludeStatistics} label="Download statistics"/>
				<Toggle checked={includeCache} onChange={setIncludeCache} label="Cached content of remote repositories" description="Can be fetched from the upstream again"/>
				{kind === 'repositories' && <Toggle checked={includeGrants} onChange={setIncludeGrants} label="Grants"/>}
				<Field group label="Encryption" hint={mode === 'typed' ? 'Only for this archive, it can not be recovered.' : mode === 'server' ? `Encrypted like the scheduled backups with ${SERVER_PASSPHRASE}.` : undefined}>
					<Segmented<PassphraseMode> label="Encryption" value={mode} onChange={setMode} options={[
						...(serverPassphrase ? [{id: 'server' as const, label: 'Server passphrase'}] : []),
						{id: 'typed', label: 'Own passphrase'},
						{id: 'none', label: 'None'},
					]}/>
				</Field>
				{mode === 'typed' && (
					<div className="form-row">
						<Field label="Passphrase" hint={`At least ${MIN_PASSPHRASE} characters`}>
							<input type="password" value={passphrase} onChange={event => setPassphrase(event.target.value)} autoComplete="new-password"/>
						</Field>
						<Field label="Repeat the passphrase">
							<input type="password" value={repeated} onChange={event => setRepeated(event.target.value)} autoComplete="new-password"/>
						</Field>
					</div>
				)}
				{kind === 'full' && plain && (
					<>
						<p className="warning-text small">A full backup holds every secret of the instance, including the password pepper. Without encryption, protect it like the server itself.</p>
						<label className="checkbox-inline">
							<input type="checkbox" checked={unencrypted} onChange={event => setUnencrypted(event.target.checked)}/>
							<span>Write the full backup without encryption</span>
						</label>
					</>
				)}
				{estimate && (
					<p className={`small ${fits ? 'muted' : 'danger-text'}`}>
						About {formatBytes(estimate.blobBytes)}, {formatBytes(estimate.freeBytes)} free in the backup directory{fits ? '.' : ', the backup does not fit.'}
					</p>
				)}
				{error && <ErrorBox error={error}/>}
				<div className="modal-footer">
					<Button onClick={onClose} disabled={working}>Cancel</Button>
					<Button variant="primary" type="submit" disabled={working || !fits}><Icon name="backup" size={16}/>{working ? 'Starting…' : 'Start backup'}</Button>
				</div>
			</form>
		</Modal>
	);
}

/**
 * Whether an archive is encrypted, an unencrypted full backup is marked as a warning because it carries every secret of the instance.
 */
function EncryptionBadge({archive}: { archive: Archive }) {
	if (archive.encrypted) {
		return <Badge tone="accent">encrypted</Badge>;
	}
	if ((archive.manifest?.kind ?? archive.kind) === 'full') {
		return <Tooltip content="Carries every secret of the instance in plain form, protect it like the server itself."><Badge tone="warning">not encrypted</Badge></Tooltip>;
	}
	return null;
}

function VerificationBadge({archive}: { archive: Archive }) {
	const verification = archive.lastVerify;
	if (!verification) {
		return null;
	}
	if (running(verification.status)) {
		return <Badge tone="accent">verifying</Badge>;
	}
	const when = formatRelative(verification.finishedAt ?? verification.startedAt);
	return verification.status === 'completed'
		? <Tooltip content={`Read completely ${when}: ${formatNumber(verification.blobs)} blobs and ${formatNumber(verification.rows)} rows match.`}><Badge tone="success">verified</Badge></Tooltip>
		: <Tooltip content={`Verification failed ${when}: ${verification.error ?? 'unknown error'}`}><Badge tone="danger">damaged</Badge></Tooltip>;
}

function Archives({list, origins, title, empty, upload: canUpload, imports}: {
	list: Async<BackupList>;
	origins?: Archive['origin'][];
	title: string;
	empty: string;
	upload?: boolean;
	imports?: boolean;
}) {
	const {notify} = useSession();
	const input = useRef<HTMLInputElement>(null);
	const [uploading, setUploading] = useState<number>();
	const [importing, setImporting] = useState<Archive>();
	const [verifying, setVerifying] = useState<Archive>();
	const [report, setReport] = useState<Archive>();
	const [deleting, setDeleting] = useState<Archive>();
	const serverPassphrase = list.data?.scheduledEncrypted ?? false;
	const shown = (list.data?.archives ?? []).filter(archive => !origins || origins.includes(archive.origin));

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
	const verify = async (archive: Archive, passphrase: PassphraseChoice) => {
		await api.verifyBackup(archive.id, passphrase);
		notify('Verification started');
		list.reload();
	};

	return (
		<Card title={title} actions={canUpload && (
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
		)}>
			{list.data && canUpload && <p className="muted small card-intro">Stored in <code>{list.data.directory}</code>, limited by its free disk space.</p>}
			{list.error && <ErrorBox error={list.error} onRetry={list.reload}/>}
			{!list.data ? (!list.error && <Spinner rows={2}/>) : shown.length === 0 ? <Empty title={empty}/> : (
				<div className="table-wrap">
					<table className="table">
						<thead>
						<tr>
							<th>Archive</th>
							<th>Size</th>
							<th>Status</th>
							{imports && <th>Last import</th>}
							<th/>
						</tr>
						</thead>
						<tbody>
						{shown.map(archive => (
							<tr key={archive.id}>
								<td>
									<div className="cell-inline">
										<strong>{contents(archive)}</strong>
										{!origins && archive.origin === 'schedule' && <Badge>scheduled</Badge>}
										{archive.origin === 'upload' && <Badge>uploaded</Badge>}
										<EncryptionBadge archive={archive}/>
									</div>
									<div className="muted small" title={formatDate(archive.createdAt)}>
										{formatRelative(archive.createdAt)}{archive.createdBy && archive.createdBy !== 'schedule' ? ` by ${archive.createdBy}` : ''}{archive.manifest ? ` · server ${archive.manifest.serverVersion}` : ''}
									</div>
								</td>
								<td className="nowrap">{archive.status === 'completed' ? formatBytes(archive.size) : ''}</td>
								<td>
									<span className="cell-inline">
										<Badge tone={STATUS[archive.status].tone}>{STATUS[archive.status].label}</Badge>
										<VerificationBadge archive={archive}/>
									</span>
									{archive.progress && (archive.status !== 'completed' || running(archive.lastVerify?.status)) && <Progress progress={archive.progress}/>}
									{archive.error && <div className="danger-text small">{archive.error}</div>}
									{archive.warnings.length > 0 && (
										<Tooltip content={<ul className="backup-warnings">{archive.warnings.map((warning, index) => <li key={index}>{warning}</li>)}</ul>}>
											<span className="warning-text small">{archive.warnings.length === 1 ? '1 warning' : `${archive.warnings.length} warnings`}</span>
										</Tooltip>
									)}
								</td>
								{imports && <td>
									{archive.lastImport && (
										<>
											<button type="button" className="link" onClick={() => setReport(archive)}>
												<Badge tone={STATUS[archive.lastImport.status].tone}>{archive.lastImport.mode === 'full' ? 'restore' : 'import'} {STATUS[archive.lastImport.status].label}</Badge>
											</button>
											{archive.status === 'completed' && archive.progress && running(archive.lastImport.status) && <Progress progress={archive.progress}/>}
											<div className="muted small">{formatRelative(archive.lastImport.startedAt)} by {archive.lastImport.startedBy}</div>
										</>
									)}
								</td>}
								<td className="actions nowrap">
									<span className="row-actions">
										<Button small variant="ghost" disabled={archive.status !== 'completed'} onClick={() => download(archive)}><Icon name="download" size={14}/>Download</Button>
										{imports && <Button small variant="ghost" disabled={archive.status !== 'completed' || busy(archive)} onClick={() => setImporting(archive)}>Import</Button>}
										<Menu label="Archive actions" items={[
											{
												label: 'Verify', icon: 'check', disabled: archive.status !== 'completed' || busy(archive),
												title: busy(archive) ? 'An export, import or verification of it runs' : 'Reads the whole archive without importing it',
												onSelect: () => archive.encrypted ? setVerifying(archive) : verify(archive, {}).catch(e => notify(errorText(e), 'error')),
											},
											{label: 'Delete', icon: 'trash', danger: true, disabled: busy(archive), onSelect: () => setDeleting(archive)},
										]}/>
									</span>
								</td>
							</tr>
						))}
						</tbody>
					</table>
				</div>
			)}
			{importing && <ImportDialog archive={importing} serverPassphrase={serverPassphrase} onClose={() => setImporting(undefined)} onStarted={list.reload}/>}
			{verifying && <VerifyDialog archive={verifying} serverPassphrase={serverPassphrase} onVerify={passphrase => verify(verifying, passphrase)} onClose={() => setVerifying(undefined)}/>}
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
 * Asks for the passphrase of an encrypted archive before it is verified.
 */
function VerifyDialog({archive, serverPassphrase, onVerify, onClose}: { archive: Archive; serverPassphrase: boolean; onVerify: (passphrase: PassphraseChoice) => Promise<void>; onClose: () => void }) {
	const [mode, setMode] = useState<PassphraseMode>(serverPassphrase && archive.origin === 'schedule' ? 'server' : 'typed');
	const [passphrase, setPassphrase] = useState('');
	const [working, setWorking] = useState(false);
	const [error, setError] = useState<string>();
	const start = async () => {
		setWorking(true);
		setError(undefined);
		try {
			await onVerify(choice(mode, passphrase));
			onClose();
		} catch (e) {
			setError(errorText(e));
			setWorking(false);
		}
	};
	return (
		<Modal title="Verify archive" onClose={onClose} footer={
			<>
				<Button onClick={onClose} disabled={working}>Cancel</Button>
				<Button variant="primary" onClick={start} disabled={working || (mode === 'typed' && passphrase === '')}>{working ? 'Starting…' : 'Verify'}</Button>
			</>
		}>
			<div className="form">
				<OpenPassphrase serverPassphrase={serverPassphrase} mode={mode} onMode={setMode} passphrase={passphrase} onPassphrase={setPassphrase}/>
				{error && <ErrorBox error={error}/>}
			</div>
		</Modal>
	);
}

/**
 * The subjects typed for an archive without a list of subjects, separated by commas or whitespace.
 */
function parseSubjects(text: string): string[] {
	return [...new Set(text.split(/[\s,]+/).map(subject => subject.trim()).filter(subject => subject !== ''))];
}

function ImportDialog({archive: initial, serverPassphrase, onClose, onStarted}: { archive: Archive; serverPassphrase: boolean; onClose: () => void; onStarted: () => void }) {
	const {notify} = useSession();
	const [archive, setArchive] = useState(initial);
	const manifest = archive.manifest;
	const [passphraseMode, setPassphraseMode] = useState<PassphraseMode>(serverPassphrase && initial.origin === 'schedule' ? 'server' : 'typed');
	const [passphrase, setPassphrase] = useState('');
	const [mode, setMode] = useState<BackupKind>('repositories');
	const [selected, setSelected] = useState<string[]>(() => manifest?.repositories.map(repositoryRef) ?? []);
	const [conflict, setConflict] = useState<Conflict>('skip');
	const [includeGrants, setIncludeGrants] = useState(true);
	const [grantSubjects, setGrantSubjects] = useState<string[]>([]);
	// An archive of an older server lists no subjects, they are typed by hand as user:<name> or group:<name>
	const [typedSubjects, setTypedSubjects] = useState('');
	const listedSubjects = manifest?.grantSubjects ?? [];
	const [confirmation, setConfirmation] = useState('');
	const [working, setWorking] = useState(false);
	const [error, setError] = useState<string>();
	const full = manifest?.kind === 'full';
	const confirmed = confirmation.trim().toLowerCase() === RESTORE_WORD;
	const secret = archive.encrypted ? choice(passphraseMode, passphrase) : {};
	const toggle = (name: string) => setSelected(current => current.includes(name) ? current.filter(other => other !== name) : [...current, name]);

	const inspect = async () => {
		setWorking(true);
		setError(undefined);
		try {
			const inspected = await api.inspectBackup(archive.id, secret);
			setArchive(inspected);
			setSelected(inspected.manifest?.repositories.map(repositoryRef) ?? []);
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
				? {mode, confirm: confirmed, ...secret}
				: {mode, repositories: selected, conflict, includeGrants, grantSubjects: !includeGrants ? [] : listedSubjects.length > 0 ? grantSubjects : parseSubjects(typedSubjects), ...secret});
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
				<Button variant={mode === 'full' ? 'danger' : 'primary'} onClick={start}
						disabled={working || !manifest || (mode === 'repositories' && selected.length === 0) || (mode === 'full' && !confirmed)}>
					{working ? 'Starting…' : mode === 'full' ? 'Restore the instance' : 'Import repositories'}
				</Button>
			</>
		}>
			<div className="form">
				{archive.encrypted && (
					<OpenPassphrase serverPassphrase={serverPassphrase} mode={passphraseMode} onMode={setPassphraseMode} passphrase={passphrase} onPassphrase={setPassphrase}
									action={!manifest && <Button onClick={inspect} disabled={working || (passphraseMode === 'typed' && passphrase === '')}>Read contents</Button>}/>
				)}
				{manifest && (
					<>
						<p className="muted small">
							Server {manifest.serverVersion}, {formatRelative(manifest.createdAt)}, {formatNumber(manifest.blobs)} blobs with {formatBytes(manifest.blobBytes)}.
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
									Replaces every repository, user, group, grant, token, webhook and setting of this instance with the backup. Everybody signs in again with the restored accounts.
								</p>
								<Field label={`Type ${RESTORE_WORD} to confirm`}>
									<input value={confirmation} onChange={event => setConfirmation(event.target.value)} autoComplete="off" spellCheck={false} placeholder={RESTORE_WORD}/>
								</Field>
							</>
						) : (
							<>
								<Field group label="Repositories">
									<div className="checkbox-list backup-repositories">
										{manifest.repositories.map(repository => (
											<label key={repositoryRef(repository)}>
												<input type="checkbox" checked={selected.includes(repositoryRef(repository))} onChange={() => toggle(repositoryRef(repository))}/>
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
								<Toggle checked={includeGrants} onChange={setIncludeGrants} label="Grants" help="Only for the users and groups selected below, a name of another server may be someone else here."/>
								{includeGrants && listedSubjects.length === 0 && (
									<Field label="Grant to" hint="As user:<name> or group:<name>, separated by commas">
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
						{formatNumber(report.blobs)} blobs stored, {formatNumber(report.blobsPresent)} already present. Rows: {rows.length === 0 ? 'none' : rows.map(([table, count]) => `${table} ${formatNumber(count)}`).join(', ')}.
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

/**
 * The repositories of scheduled backups as a list to tick, none ticked writes a full backup.
 */
function RepositoryPicker({value, onChange}: { value: SettingValue; onChange: (value: SettingValue) => void }) {
	const repositories = useAsync(() => api.repositories(), []);
	// A value saved before repositories were selected with their type only has the names, which select every repository with the name
	const selected = typeof value === 'string' ? value.split(',').map(name => name.trim()).filter(Boolean).flatMap(name => {
		const named = name.includes('/') ? [] : (repositories.data ?? []).filter(repository => repository.name === name).map(repositoryRef);
		return named.length > 0 ? named : [name];
	}) : [];
	const toggle = (name: string) => {
		const next = selected.includes(name) ? selected.filter(other => other !== name) : [...selected, name];
		onChange(next.length === 0 ? null : next.join(','));
	};
	return (
		<Field group label="Repositories" hint={selected.length === 0 ? 'None selected, a full backup of the instance is written.' : `${selected.length} selected.`}>
			{!repositories.data ? <Spinner rows={1}/> : (
				<div className="checkbox-list backup-repositories">
					{repositories.data.map(repository => (
						<label key={repositoryRef(repository)}>
							<input type="checkbox" checked={selected.includes(repositoryRef(repository))} onChange={() => toggle(repositoryRef(repository))}/>
							<span className="ellipsis">{repository.name}</span>
							<TypeBadge type={repository.type}/>
						</label>
					))}
					{/* A repository that was deleted after it was selected stays listed so it can be removed */}
					{selected.filter(name => !repositories.data!.some(repository => repositoryRef(repository) === name)).map(name => (
						<label key={name}>
							<input type="checkbox" checked onChange={() => toggle(name)}/>
							<span className="ellipsis">{name}</span>
							<Badge tone="danger">missing</Badge>
						</label>
					))}
				</div>
			)}
		</Field>
	);
}

