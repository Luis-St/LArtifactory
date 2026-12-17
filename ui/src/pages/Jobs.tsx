import {type FormEvent, useEffect, useRef, useState} from 'react';
import {api} from '../api';
import {Icon} from '../components/icons';
import {describeInterval, describeTrigger, formatDuration, INTERVAL_UNITS, type IntervalUnit, MAX_INTERVAL_MINUTES, splitInterval, useJobs} from '../components/jobs';
import {Select} from '../components/Select';
import {Badge, Button, Card, ErrorBox, errorText, PageHeader, Spinner, Toggle} from '../components/ui';
import {formatDate, formatRelative} from '../format';
import {href} from '../router';
import {useSession} from '../session';
import type {Job} from '../types';

type AreaId = 'storage' | 'cleanup' | 'security' | 'backup' | 'maintenance' | 'other';

/** The areas the jobs are grouped by, in the order of the page. */
const AREAS: { id: AreaId; title: string; intro?: string }[] = [
	{id: 'storage', title: 'Storage', intro: 'Keep the stored files and the database consistent.'},
	{
		id: 'cleanup', title: 'Repository cleanup',
		intro: 'Each repository sets its own limits in its settings, the switch here only allows the job to run. '
			+ 'A repository starts with a dry run that only reports what would be deleted, switch it off there once the report looks right.',
	},
	{id: 'security', title: 'Security', intro: 'Check the signatures and the known vulnerabilities of the stored packages.'},
	{id: 'backup', title: 'Backup'},
	{id: 'maintenance', title: 'Maintenance'},
	{id: 'other', title: 'Other'},
];

/** A page where a job is configured further. */
interface Link {
	label: string;
	href: string;
}

/**
 * Where a job belongs and what a user has to know about it beyond its description, by the name of the job.
 */
const JOBS: Record<string, { area: AreaId; perRepository?: string; links?: Link[] }> = {
	'storage-sweep': {area: 'storage', links: [{label: 'Storage settings', href: href('storage', 'settings')}]},
	integrity: {
		area: 'storage',
		perRepository: 'Checks every local and remote repository, a repository can switch it off in its settings.',
		links: [{label: 'Damaged files', href: href('storage', 'integrity')}, {label: 'Storage settings', href: href('storage', 'settings')}],
	},
	'version-retention': {area: 'cleanup', perRepository: 'Does nothing until it is switched on in the settings of a local repository.'},
	'oci-untagged-cleanup': {area: 'cleanup', perRepository: 'Does nothing until it is switched on in the settings of a local OCI repository.'},
	'remote-cache-expiry': {area: 'cleanup', perRepository: 'Does nothing until it is switched on in the settings of a remote repository.'},
	signatures: {area: 'security', links: [{label: 'Signature settings', href: href('settings', 'security')}]},
	vulnerabilities: {
		area: 'security',
		perRepository: 'Scans every local and remote repository of a supported type, a repository can switch it off or hide low severities in its settings.',
		links: [{label: 'Findings', href: href('vulnerabilities')}, {label: 'Scan settings', href: href('settings', 'security')}],
	},
	backup: {area: 'backup', links: [{label: 'Contents and archives', href: href('backup', 'automatic')}]},
	maintenance: {area: 'maintenance'},
};

/**
 * Every scheduled job of the instance grouped by area, the only place where jobs are switched on, timed and started by hand, administrators only.
 * The query parameter job scrolls to a job and highlights it, the status lines on the pages of the features link here.
 */
export function JobSettings({params}: { params: URLSearchParams }) {
	const jobs = useJobs();
	const focus = params.get('job');
	const header = (
		<PageHeader title="Scheduled jobs" crumbs={[{label: 'Settings', href: href('settings')}, {label: 'Scheduled jobs'}]}
					subtitle="Recurring work of the server. The time until the next run counts from the end of the previous one, so runs never overlap."/>
	);
	if (jobs.error) {
		return (
			<>
				{header}
				<ErrorBox error={jobs.error} onRetry={jobs.reload}/>
			</>
		);
	}
	const areas = AREAS.map(area => ({...area, jobs: (jobs.data ?? []).filter(job => (JOBS[job.name]?.area ?? 'other') === area.id)})).filter(area => area.jobs.length > 0);
	return (
		<>
			{header}
			{!jobs.data ? <Spinner/> : (
				<div className="stack">
					{areas.map(area => (
						<Card key={area.id} title={area.title}>
							{area.intro && <p className="muted small card-intro">{area.intro}</p>}
							{area.jobs.map(job => <JobRow key={job.name} job={job} focused={job.name === focus} onChanged={jobs.reload}/>)}
						</Card>
					))}
				</div>
			)}
		</>
	);
}

/**
 * The interval of a job as a value and a unit, saved as minutes.
 */
function IntervalForm({job, disabled, onSave}: { job: Job; disabled: boolean; onSave: (minutes: number) => void }) {
	const initial = splitInterval(job.intervalMinutes);
	const [value, setValue] = useState(String(initial.value));
	const [unit, setUnit] = useState<IntervalUnit>(initial.unit);
	useEffect(() => {
		const split = splitInterval(job.intervalMinutes);
		setValue(String(split.value));
		setUnit(split.unit);
	}, [job.intervalMinutes]);
	const amount = Number(value);
	const minutes = amount * (INTERVAL_UNITS.find(entry => entry.value === unit)?.minutes ?? 1);
	const valid = value !== '' && Number.isInteger(amount) && amount >= 1 && minutes <= MAX_INTERVAL_MINUTES;
	const submit = (event: FormEvent) => {
		event.preventDefault();
		if (valid) {
			onSave(minutes);
		}
	};
	return (
		<form className="job-interval" onSubmit={submit}>
			<span className="small">Runs every</span>
			<input type="number" min={1} step={1} value={value} onChange={event => setValue(event.target.value)} className="input-number" aria-label={`Interval of ${job.label}`}/>
			<Select label={`Unit of the interval of ${job.label}`} value={unit} onChange={setUnit} options={INTERVAL_UNITS.map(entry => ({value: entry.value, label: entry.label}))}/>
			<Button small type="submit" disabled={disabled || !valid || minutes === job.intervalMinutes}>Save</Button>
			{!valid && value !== '' && <span className="small danger-text">Between 1 minute and 7 days</span>}
		</form>
	);
}

function JobRow({job, focused, onChanged}: { job: Job; focused: boolean; onChanged: () => void }) {
	const {notify} = useSession();
	const [busy, setBusy] = useState(false);
	const [highlight, setHighlight] = useState(focused);
	const element = useRef<HTMLDivElement>(null);
	const info = JOBS[job.name];
	const run = job.lastRun;
	useEffect(() => {
		if (!focused) {
			return;
		}
		element.current?.scrollIntoView({block: 'center', behavior: 'smooth'});
		setHighlight(true);
		const timer = setTimeout(() => setHighlight(false), 2500);
		return () => clearTimeout(timer);
	}, [focused]);

	const act = async (action: () => Promise<unknown>, message: string) => {
		setBusy(true);
		try {
			await action();
			notify(message);
			onChanged();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setBusy(false);
		}
	};

	return (
		<div ref={element} id={`job-${job.name}`} className={`job${highlight ? ' job-highlight' : ''}`}>
			<div className="job-head">
				<div>
					<span className="cell-inline">
						<strong>{job.label}</strong>
						{job.runningSince ? <Badge tone="accent">running</Badge> : job.enabled ? <Badge tone="success">on</Badge> : <Badge>off</Badge>}
						{job.perRepository && <Badge title="Also switched on or off in the settings of each repository">per repository</Badge>}
					</span>
					<span className="muted small job-description">{job.description}.</span>
				</div>
				<Button small onClick={() => act(() => api.runJob(job.name), `${job.label} started`)} disabled={busy || job.runningSince !== null}>
					<Icon name="play" size={14}/>Run now
				</Button>
			</div>
			{job.perRepository && (
				<p className="small job-note">
					<Icon name="info" size={13}/>
					<span>{info?.perRepository ?? 'Switched on and configured in the settings of each repository.'} The repository settings of the job only appear while it is on here.</span>
				</p>
			)}
			<div className="job-controls">
				<Toggle checked={job.enabled} disabled={busy} label="Run on a schedule"
						onChange={value => act(() => api.updateSettings({[job.enabledSetting]: value}), `${job.label} ${value ? 'switched on' : 'switched off'}`)}/>
				<IntervalForm job={job} disabled={busy} onSave={minutes => act(() => api.updateSettings({[job.intervalSetting]: minutes}), `${job.label} now runs ${describeInterval(minutes)}`)}/>
			</div>
			<div className="job-schedule small">
				{job.runningSince ? <span>Running since {formatRelative(job.runningSince)}.</span>
					: job.enabled ? <span>Runs {describeInterval(job.intervalMinutes)}{job.nextRunAt && <>, next run <span title={formatDate(job.nextRunAt)}>{formatRelative(job.nextRunAt)}</span></>}.</span>
						: <span className="muted">Does not run on its own, Run now still starts it once.</span>}
				{info?.links?.map(link => <a key={link.href} className="link" href={link.href}>{link.label}</a>)}
			</div>
			<div className={`job-run small${run && !run.success ? ' job-run-failed' : ''}`}>
				{!run ? <span className="muted">Never ran.</span> : (
					<>
						<span title={`Started ${formatDate(run.startedAt)}, finished ${formatDate(run.finishedAt)}`}>
							Last run {formatRelative(run.finishedAt)} {run.success ? <Badge tone="success">succeeded</Badge> : <Badge tone="danger">failed</Badge>}
							<span className="muted"> {describeTrigger(run)}, took {formatDuration(run.startedAt, run.finishedAt)}</span>
						</span>
						{(run.error ?? run.summary) && <div className={run.success ? 'job-run-summary' : 'danger-text job-run-summary'}>{run.error ?? run.summary}</div>}
					</>
				)}
			</div>
		</div>
	);
}
