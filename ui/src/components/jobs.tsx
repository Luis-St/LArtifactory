import {useEffect, useState} from 'react';
import {api} from '../api';
import {formatDate, formatRelative} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';
import type {Job, JobRun} from '../types';
import {Badge, Spinner} from './ui';

/** The longest interval the server accepts, a week. */
export const MAX_INTERVAL_MINUTES = 7 * 24 * 60;

export type IntervalUnit = 'minutes' | 'hours' | 'days';

export const INTERVAL_UNITS: { value: IntervalUnit; label: string; minutes: number }[] = [
	{value: 'minutes', label: 'minutes', minutes: 1},
	{value: 'hours', label: 'hours', minutes: 60},
	{value: 'days', label: 'days', minutes: 24 * 60},
];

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

export function formatDuration(start: string, end: string): string {
	const millis = Math.max(0, new Date(end).getTime() - new Date(start).getTime());
	return millis < 1000 ? `${millis} ms` : millis < 60_000 ? `${(millis / 1000).toFixed(1)} s` : `${Math.round(millis / 60_000)} min`;
}

/** Who or what started a run. */
export function describeTrigger(run: JobRun): string {
	return run.trigger === 'schedule' ? 'on schedule' : `started by ${run.trigger}`;
}

/**
 * The job on the page of the scheduled jobs, which scrolls to it and highlights it.
 */
export function jobHref(name: string): string {
	return `${href('settings', 'jobs')}?job=${encodeURIComponent(name)}`;
}

/**
 * Keeps the jobs current while one of them runs, a run happens in the background and its result arrives later.
 */
export function useJobs() {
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

/**
 * A read-only line with the state of one job for the page of its feature: whether it runs, the result of its last run and its next run.
 * It is changed only on the page of the scheduled jobs, the line links there, so the controls of a job exist once.
 *
 * @param disabledHint What a switched off job means for the page, e.g. that a list is not updated
 */
export function JobStatus({name, disabledHint}: { name: string; disabledHint?: string }) {
	const jobs = useJobs();
	const [, setTick] = useState(0);
	// The relative times stay current while the page is open
	useEffect(() => {
		const timer = setInterval(() => setTick(value => value + 1), 60_000);
		return () => clearInterval(timer);
	}, []);
	const job: Job | undefined = jobs.data?.find(candidate => candidate.name === name);
	if (!job) {
		return jobs.error || jobs.data ? null : <Spinner rows={1}/>;
	}
	const run = job.lastRun;
	const failed = run !== null && !run.success;
	const tone = !job.enabled || failed ? ' notice-warning' : '';
	return (
		<div className={`notice small job-status${tone}`}>
			<span className="job-status-text">
				{job.runningSince ? <Badge tone="accent">running</Badge> : job.enabled ? <Badge tone="success">on</Badge> : <Badge tone="warning">off</Badge>}
				<span>
					<strong>{job.label}</strong>
					{job.runningSince ? ` is running since ${formatRelative(job.runningSince)}.`
						: !job.enabled ? ` is switched off.${disabledHint ? ' ' + disabledHint : ''}`
							: ` runs ${describeInterval(job.intervalMinutes)}${job.nextRunAt ? `, next ${formatRelative(job.nextRunAt)}` : ''}.`}
					{run && !job.runningSince && (
						<span title={`Finished ${formatDate(run.finishedAt)}`}>
							{' '}Last run {formatRelative(run.finishedAt)} {run.success ? 'succeeded' : <span className="danger-text">failed</span>}.
						</span>
					)}
					{!run && !job.runningSince && ' It never ran.'}
				</span>
			</span>
			<a className="link nowrap" href={jobHref(name)}>Configure</a>
			{failed && run.error && <span className="danger-text job-status-error">{run.error}</span>}
		</div>
	);
}
