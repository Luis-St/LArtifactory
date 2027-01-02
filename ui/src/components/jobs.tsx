import {type FormEvent, type ReactNode, useEffect, useRef, useState} from 'react';
import {api} from '../api';
import {formatDate, formatRelative} from '../format';
import {type Async, useAsync} from '../hooks';
import {href, useRoute, repositoryHref} from '../router';
import {useSession} from '../session';
import type {Job} from '../types';
import {Icon} from './icons';
import {Select} from './Select';
import {Badge, Button, Card, errorText, Toggle} from './ui';
import {repositoryRef} from '../types';

/** The longest interval the server accepts, a week. */
export const MAX_INTERVAL_MINUTES = 7 * 24 * 60;

export type IntervalUnit = 'minutes' | 'hours' | 'days';

export const INTERVAL_UNITS: { value: IntervalUnit; label: string; minutes: number }[] = [
	{value: 'minutes', label: 'minutes', minutes: 1},
	{value: 'hours', label: 'hours', minutes: 60},
	{value: 'days', label: 'days', minutes: 24 * 60},
];

/**
 * The page each job lives on, where it is switched on, timed and started and where its result is shown.
 * The status lines on other pages link there, and the command palette lists the jobs with it.
 */
export const JOB_PAGES: Record<string, { label: string; page: string; path: string[] }> = {
	backup: {label: 'Scheduled backup', page: 'Backup › Automatic', path: ['backup', 'automatic']},
	integrity: {label: 'Storage integrity check', page: 'Storage › Integrity', path: ['storage', 'integrity']},
	'storage-sweep': {label: 'Full storage sweep', page: 'Storage', path: ['storage']},
	maintenance: {label: 'Maintenance', page: 'Settings', path: ['settings']},
	signatures: {label: 'Signature verification', page: 'Settings › Security', path: ['settings', 'security']},
	vulnerabilities: {label: 'Vulnerability scan', page: 'Settings › Security', path: ['settings', 'security']},
	'version-retention': {label: 'Version retention', page: 'Settings › Repository cleanup', path: ['settings', 'cleanup']},
	'oci-untagged-cleanup': {label: 'OCI untagged manifest cleanup', page: 'Settings › Repository cleanup', path: ['settings', 'cleanup']},
	'remote-cache-expiry': {label: 'Remote cache expiry', page: 'Settings › Repository cleanup', path: ['settings', 'cleanup']},
};

/**
 * The page of a job, the query parameter job scrolls to it when a page holds several jobs.
 */
export function jobHref(name: string): string {
	const page = JOB_PAGES[name];
	return page ? `${href(...page.path)}?job=${encodeURIComponent(name)}` : href('settings');
}

/**
 * An interval in the largest unit that holds it exactly, 120 minutes are shown as 2 hours and 90 minutes stay 90 minutes.
 */
export function splitInterval(minutes: number): { value: number; unit: IntervalUnit } {
	for (const unit of [...INTERVAL_UNITS].reverse()) {
		if (minutes % unit.minutes === 0) {
			return {value: minutes / unit.minutes, unit: unit.value};
		}
	}
	return {value: minutes, unit: 'minutes'};
}

function plural(amount: number, unit: string): string {
	return `${amount} ${unit}${amount === 1 ? '' : 's'}`;
}

/**
 * How often a job runs in words, e.g. every 15 minutes, every hour, every 2 days or once a week.
 */
export function describeInterval(minutes: number): string {
	if (minutes === MAX_INTERVAL_MINUTES) {
		return 'once a week';
	}
	const days = Math.floor(minutes / 1440);
	const hours = Math.floor((minutes % 1440) / 60);
	const rest = minutes % 60;
	const parts = [days > 0 && plural(days, 'day'), hours > 0 && plural(hours, 'hour'), rest > 0 && plural(rest, 'minute')].filter(Boolean) as string[];
	if (parts.length === 1 && parts[0].startsWith('1 ')) {
		return `every ${parts[0].substring(2)}`;
	}
	return `every ${parts.join(' and ')}`;
}

/**
 * Keeps the jobs current while one of them runs, a run happens in the background and its result arrives later.
 */
export function useJobs(): Async<Job[]> {
	const jobs = useAsync(() => api.jobs(), []);
	const running = (jobs.data ?? []).some(job => job.runningSince !== null);
	useEffect(() => {
		if (!running) {
			return;
		}
		const timer = setInterval(jobs.reload, 1500);
		return () => clearInterval(timer);
	}, [running, jobs.reload]);
	return jobs;
}

/** Rerenders every minute, so relative times stay current while a page is open. */
function useMinuteTick() {
	const [, setTick] = useState(0);
	useEffect(() => {
		const timer = setInterval(() => setTick(value => value + 1), 60_000);
		return () => clearInterval(timer);
	}, []);
}

/**
 * The one-line state of a job: whether it runs, its next run and the result of its last run.
 *
 * @param link Whether the line links to the page of the job, false on that page itself
 * @param disabledHint What a switched off job means for the page, e.g. that a list is not updated
 */
export function JobBanner({job, link, disabledHint}: { job: Job; link?: boolean; disabledHint?: string }) {
	useMinuteTick();
	const run = job.lastRun;
	const failed = run !== null && !run.success;
	const tone = !job.enabled || failed ? ' notice-warning' : '';
	return (
		<div className={`notice small job-status${tone}`}>
			<span className="job-status-text">
				{job.runningSince ? <Badge tone="accent">running</Badge> : job.enabled ? <Badge tone="success">on</Badge> : <Badge tone="warning">off</Badge>}
				<span>
					<strong>{JOB_PAGES[job.name]?.label ?? job.label}</strong>
					{job.runningSince ? ` is running since ${formatRelative(job.runningSince)}.`
						: !job.enabled ? ` is switched off.${disabledHint ? ' ' + disabledHint : ''}`
							: <> runs {describeInterval(job.intervalMinutes)}{job.nextRunAt && <>, next <span title={formatDate(job.nextRunAt)}>{formatRelative(job.nextRunAt)}</span></>}.</>}
					{run && !job.runningSince && (
						<span title={`Finished ${formatDate(run.finishedAt)}${run.trigger === 'schedule' ? '' : `, started by ${run.trigger}`}`}>
							{' '}Last run {formatRelative(run.finishedAt)} {run.success ? 'succeeded' : <span className="danger-text">failed</span>}.
						</span>
					)}
					{!run && !job.runningSince && ' It never ran.'}
				</span>
			</span>
			{link && JOB_PAGES[job.name] && <a className="link nowrap" href={jobHref(job.name)}>{JOB_PAGES[job.name].page}</a>}
			{failed && run.error && <span className="danger-text job-status-error">{run.error}</span>}
		</div>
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
			<span className="small">Every</span>
			<input type="number" min={1} step={1} value={value} onChange={event => setValue(event.target.value)} className="input-number" aria-label={`Interval of ${job.label}`}/>
			<Select label={`Unit of the interval of ${job.label}`} value={unit} onChange={setUnit} options={INTERVAL_UNITS.map(entry => ({value: entry.value, label: entry.label}))}/>
			<Button small type="submit" disabled={disabled || !valid || minutes === job.intervalMinutes}>Save</Button>
			{!valid && value !== '' && <span className="small danger-text">Between 1 minute and 7 days</span>}
		</form>
	);
}

/** One fact about a job, e.g. the number of kept archives. */
export interface JobFact {
	label: string;
	value: ReactNode;
}

/**
 * A job on the page where it lives: its status line, then a card with its switch, its interval, a button to start it,
 * the facts that matter for this job and the result of its last run.
 *
 * @param description What the job does in a short sentence, the description of the server by default
 * @param facts What the job covers and what it found, in the terms of the job
 * @param result The result of the last run in the terms of the job, the summary of the server by default
 */
export function JobSection({job, onChanged, description, facts, result, disabledHint, children}: {
	job: Job;
	onChanged: () => void;
	description?: ReactNode;
	facts?: JobFact[];
	result?: ReactNode;
	disabledHint?: string;
	children?: ReactNode;
}) {
	const {notify} = useSession();
	const {params} = useRoute();
	const [busy, setBusy] = useState(false);
	const [highlight, setHighlight] = useState(false);
	const element = useRef<HTMLDivElement>(null);
	const focused = params.get('job') === job.name;
	const label = JOB_PAGES[job.name]?.label ?? job.label;
	useEffect(() => {
		if (!focused) {
			return;
		}
		element.current?.scrollIntoView({block: 'start', behavior: 'smooth'});
		setHighlight(true);
		const timer = setTimeout(() => setHighlight(false), 2000);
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

	const run = job.lastRun;
	const summary = result ?? (run?.success && run.summary ? run.summary : null);
	return (
		<div ref={element} id={`job-${job.name}`} className="stack job-section">
			<JobBanner job={job} disabledHint={disabledHint}/>
			<Card className={highlight ? 'job-card job-highlight' : 'job-card'} title={label} actions={
				<Button small onClick={() => act(() => api.runJob(job.name), `${label} started`)} disabled={busy || job.runningSince !== null}>
					<Icon name="play" size={14}/>Run now
				</Button>
			}>
				<p className="muted small job-description">{description ?? `${job.description}.`}</p>
				<div className="job-controls">
					<Toggle checked={job.enabled} disabled={busy} label="Run on a schedule"
							onChange={value => act(() => api.updateSettings({[job.enabledSetting]: value}), `${label} ${value ? 'switched on' : 'switched off'}`)}/>
					<IntervalForm job={job} disabled={busy} onSave={minutes => act(() => api.updateSettings({[job.intervalSetting]: minutes}), `${label} now runs ${describeInterval(minutes)}`)}/>
				</div>
				{facts && facts.length > 0 && (
					<dl className="job-facts">
						{facts.map(fact => (
							<div key={fact.label}>
								<dt>{fact.label}</dt>
								<dd>{fact.value}</dd>
							</div>
						))}
					</dl>
				)}
				{children}
				{summary && <p className="small job-result"><span className="muted">Last result</span> {summary}</p>}
			</Card>
		</div>
	);
}

/**
 * The repositories a job per repository is switched on for, each linked to its settings, with a dry run marked.
 */
export function JobRepositories({job, empty, limit = 8}: { job: Job; empty: string; limit?: number }) {
	const [all, setAll] = useState(false);
	if (job.repositories.length === 0) {
		return <span className="muted">{empty}</span>;
	}
	const hidden = all ? 0 : Math.max(0, job.repositories.length - limit);
	return (
		<span className="job-repositories">
			{job.repositories.slice(0, job.repositories.length - hidden).map(repository => (
				<a key={repositoryRef(repository)} className="job-repository" href={`${repositoryHref(repositoryRef(repository))}?tab=settings`}>
					<span>{repository.name}</span>
					{repository.dryRun === true && <Badge tone="warning">dry run</Badge>}
				</a>
			))}
			{hidden > 0 && <button type="button" className="link small" onClick={() => setAll(true)}>{hidden} more</button>}
		</span>
	);
}
