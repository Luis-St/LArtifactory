import {type ReactNode, useEffect, useState} from 'react';
import {api} from '../api';
import {Icon} from '../components/icons';
import {groupSettings, SettingsCard} from '../components/settings';
import {Badge, Button, Card, type Crumb, ErrorBox, errorText, PageHeader, Spinner, Toggle} from '../components/ui';
import {formatDate, formatRelative} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import type {Job, Setting} from '../types';

/** The settings the jobs card edits itself, they are left out of the setting groups. */
const JOB_GROUP = 'Jobs';

/**
 * A page of settings about one topic, the groups and jobs it shows are picked by name.
 */
interface SettingsTopic {
	title: string;
	subtitle: ReactNode;
	crumbs?: Crumb[];
	/** The setting groups shown, undefined for every group no topic page and no feature page shows. */
	groups?: string[];
	/** The jobs shown by name, all for every job, undefined for the jobs no topic page and no feature page shows. */
	jobs?: string[] | 'all';
}

/** The groups and jobs shown on the pages of their feature, the backup page edits the backup settings and runs the backup job. */
const FEATURE_GROUPS = ['Backup'];
const FEATURE_JOBS = ['backup'];

const TOPICS = {
	general: {
		title: 'Settings',
		subtitle: <>
			Runtime settings of this instance, changes apply right away and are recorded in the audit log. Environment variables configure what the server needs to start.
			Signatures and vulnerability scans are under <a className="link" href={href('settings', 'security')}>security</a>,
			the storage under <a className="link" href={href('storage', 'settings')}>storage settings</a> and scheduled backups under <a className="link" href={href('backup', 'automatic')}>automatic backups</a>.
		</>,
	},
	security: {
		title: 'Security',
		subtitle: 'Signing of artifacts, the signature policy and the vulnerability scans. Changes apply right away and are recorded in the audit log.',
		crumbs: [{label: 'Settings', href: href('settings')}, {label: 'Security'}],
		groups: ['Signatures', 'Vulnerabilities'],
		jobs: ['signatures', 'vulnerabilities'],
	},
	jobs: {
		title: 'Scheduled jobs',
		subtitle: 'Every job of the instance in one place, the jobs are also shown next to the settings of their feature. A job can be started by hand whether it is enabled or not.',
		crumbs: [{label: 'Settings', href: href('settings')}, {label: 'Scheduled jobs'}],
		groups: [],
		jobs: 'all',
	},
	storage: {
		title: 'Storage settings',
		subtitle: 'The storage quota, migrations, the temporary directory, full sweeps and the integrity check. Changes apply right away and are recorded in the audit log.',
		crumbs: [{label: 'Storage', href: href('storage')}, {label: 'Settings'}],
		groups: ['Storage', 'Storage integrity'],
		jobs: ['storage-sweep', 'integrity'],
	},
} satisfies Record<string, SettingsTopic>;

const TOPIC_LIST: SettingsTopic[] = Object.values(TOPICS);
const CLAIMED_GROUPS = new Set([JOB_GROUP, ...FEATURE_GROUPS, ...TOPIC_LIST.flatMap(topic => topic.groups ?? [])]);
const CLAIMED_JOBS = new Set([...FEATURE_JOBS, ...TOPIC_LIST.flatMap(topic => Array.isArray(topic.jobs) ? topic.jobs : [])]);

/**
 * The general runtime settings of the instance, administrators only.
 */
export function Settings() {
	return <SettingsView topic={TOPICS.general}/>;
}

/**
 * The settings of signatures and vulnerability scans, administrators only.
 */
export function SecuritySettings() {
	return <SettingsView topic={TOPICS.security}/>;
}

/**
 * All scheduled jobs of the instance, administrators only.
 */
export function JobSettings() {
	return <SettingsView topic={TOPICS.jobs}/>;
}

/**
 * The settings of the storage locations, migrations, sweeps and the integrity check, administrators only.
 */
export function StorageSettings() {
	return <SettingsView topic={TOPICS.storage}/>;
}

function SettingsView({topic}: { topic: SettingsTopic }) {
	const {notify} = useSession();
	const settings = useAsync(() => api.settings(), []);
	const [current, setCurrent] = useState<Setting[]>();
	useEffect(() => setCurrent(settings.data), [settings.data]);
	const header = <PageHeader title={topic.title} subtitle={topic.subtitle} crumbs={topic.crumbs}/>;

	if (settings.error) {
		return (
			<>
				{header}
				<ErrorBox error={settings.error} onRetry={settings.reload}/>
			</>
		);
	}
	const shown = (current ?? []).filter(setting => topic.groups ? topic.groups.includes(setting.group) : !CLAIMED_GROUPS.has(setting.group));
	// The groups keep the order of the topic, a group the server lists in another place would otherwise jump around
	const groups = groupSettings(shown).sort(([a], [b]) => (topic.groups?.indexOf(a) ?? 0) - (topic.groups?.indexOf(b) ?? 0));
	const jobFilter = (job: Job) => topic.jobs === 'all' || (topic.jobs ? topic.jobs.includes(job.name) : !CLAIMED_JOBS.has(job.name));

	return (
		<>
			{header}
			{!current ? <Spinner/> : (
				<div className="stack">
					{groups.map(([group, entries]) => (
						<SettingsCard key={group} title={group} settings={entries} onSave={async changes => {
							setCurrent(await api.updateSettings(changes));
							notify('Settings saved');
						}}/>
					))}
					<Jobs filter={jobFilter} onChanged={settings.reload}/>
				</div>
			)}
		</>
	);
}

/**
 * The scheduled jobs of the given names, e.g. next to the feature they belong to.
 */
export function JobList({names, title, onChanged}: { names: string[]; title?: string; onChanged?: () => void }) {
	return <Jobs filter={job => names.includes(job.name)} title={title} onChanged={onChanged ?? (() => undefined)}/>;
}

function Jobs({filter, title = 'Scheduled jobs', onChanged}: { filter: (job: Job) => boolean; title?: string; onChanged: () => void }) {
	const jobs = useAsync(() => api.jobs(), []);
	const shown = (jobs.data ?? []).filter(filter);
	const running = shown.some(job => job.runningSince !== null);
	// A started run happens in the background, the list is refreshed until it ended
	useEffect(() => {
		if (!running) {
			return;
		}
		const timer = setInterval(jobs.reload, 1500);
		return () => clearInterval(timer);
	}, [running, jobs.reload]);
	
	if (jobs.data && shown.length === 0) {
		return null;
	}
	return (
		<Card title={title}>
			<p className="muted small card-intro">Jobs run in their interval, counted from the end of the previous run. A job can be started by hand whether it is enabled or not.</p>
			{jobs.error && <ErrorBox error={jobs.error} onRetry={jobs.reload}/>}
			{!jobs.data ? (!jobs.error && <Spinner rows={2}/>) : shown.map(job => (
				<JobRow key={job.name} job={job} onChanged={() => {
					jobs.reload();
					onChanged();
				}}/>
			))}
		</Card>
	);
}

function JobRow({job, onChanged}: { job: Job; onChanged: () => void }) {
	const {notify} = useSession();
	const [interval, setIntervalText] = useState(String(job.intervalMinutes));
	const [busy, setBusy] = useState(false);
	useEffect(() => setIntervalText(String(job.intervalMinutes)), [job.intervalMinutes]);
	const run = job.lastRun;
	const parsed = Number(interval);
	const validInterval = Number.isInteger(parsed) && parsed >= 1;
	
	const update = async (changes: Record<string, boolean | number>, message: string) => {
		setBusy(true);
		try {
			await api.updateSettings(changes);
			notify(message);
			onChanged();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setBusy(false);
		}
	};
	const start = async () => {
		setBusy(true);
		try {
			await api.runJob(job.name);
			notify(`${job.label} started`);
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
						<strong>{job.label}</strong>
						{job.runningSince ? <Badge tone="accent">running</Badge> : job.enabled ? <Badge tone="success">enabled</Badge> : <Badge>disabled</Badge>}
						{job.perRepository && <Badge title="Enabled and configured per repository in the repository settings">per repository</Badge>}
					</span>
					<span className="muted small">{job.description}</span>
				</div>
				<Button small onClick={start} disabled={busy || job.runningSince !== null}><Icon name="play" size={14}/>Run now</Button>
			</div>
			<div className="job-controls">
				<Toggle checked={job.enabled} onChange={value => update({[job.enabledSetting]: value}, `${job.label} ${value ? 'enabled' : 'disabled'}`)} label="Enabled" disabled={busy}/>
				<form className="inline-form" onSubmit={event => {
					event.preventDefault();
					if (validInterval) {
						update({[job.intervalSetting]: parsed}, `Interval of ${job.label} saved`);
					}
				}}>
					<label className="cell-inline small">
						Every
						<input type="number" min={1} step={1} value={interval} onChange={event => setIntervalText(event.target.value)} className="input-number" aria-label={`Interval of ${job.label} in minutes`}/>
						minutes
					</label>
					<Button small type="submit" disabled={busy || !validInterval || parsed === job.intervalMinutes}>Save</Button>
				</form>
				<span className="muted small">
					{job.runningSince ? `Running since ${formatRelative(job.runningSince)}` : job.nextRunAt ? `Next run ${formatRelative(job.nextRunAt)}` : 'Not scheduled'}
				</span>
			</div>
			<div className="job-run small">
				{!run ? <span className="muted">Never ran</span> : (
					<span title={`Started ${formatDate(run.startedAt)}, finished ${formatDate(run.finishedAt)}`}>
						{run.success ? <Badge tone="success">succeeded</Badge> : <Badge tone="danger">failed</Badge>}
						<span className="muted"> {formatRelative(run.finishedAt)} · {run.trigger === 'schedule' ? 'scheduled' : `started by ${run.trigger}`} · {formatDuration(run.startedAt, run.finishedAt)}</span>
						{(run.error ?? run.summary) && <div className={run.success ? 'muted' : 'danger-text'}>{run.error ?? run.summary}</div>}
					</span>
				)}
			</div>
		</div>
	);
}

function formatDuration(start: string, end: string): string {
	const millis = Math.max(0, new Date(end).getTime() - new Date(start).getTime());
	return millis < 1000 ? `${millis} ms` : millis < 60_000 ? `${(millis / 1000).toFixed(1)} s` : `${Math.round(millis / 60_000)} min`;
}
