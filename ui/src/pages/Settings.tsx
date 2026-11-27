import {useEffect, useState} from 'react';
import {api} from '../api';
import {Icon} from '../components/icons';
import {groupSettings, SettingsCard} from '../components/settings';
import {Badge, Button, Card, Empty, ErrorBox, errorText, PageHeader, Spinner, Toggle} from '../components/ui';
import {formatDate, formatRelative} from '../format';
import {useAsync} from '../hooks';
import {useSession} from '../session';
import type {Job, Setting} from '../types';

/** The settings the jobs card edits itself, they are left out of the general settings. */
const JOB_GROUP = 'Jobs';

/**
 * The runtime settings of the instance and the scheduled jobs, administrators only.
 */
export function Settings() {
	const {notify} = useSession();
	const settings = useAsync(() => api.settings(), []);
	const [current, setCurrent] = useState<Setting[]>();
	useEffect(() => setCurrent(settings.data), [settings.data]);
	
	if (settings.error) {
		return (
			<>
				<PageHeader title="Settings"/>
				<ErrorBox error={settings.error} onRetry={settings.reload}/>
			</>
		);
	}
	const groups = groupSettings((current ?? []).filter(setting => setting.group !== JOB_GROUP));
	
	return (
		<>
			<PageHeader
				title="Settings"
				subtitle="Runtime settings of this instance, changes apply right away and are recorded in the audit log. Environment variables configure what the server needs to start."
			/>
			{!current ? <Spinner/> : (
				<div className="stack">
					{groups.map(([group, entries]) => (
						<SettingsCard key={group} title={group} settings={entries} onSave={async changes => {
							setCurrent(await api.updateSettings(changes));
							notify('Settings saved');
						}}/>
					))}
					<Jobs onChanged={settings.reload}/>
				</div>
			)}
		</>
	);
}

function Jobs({onChanged}: { onChanged: () => void }) {
	const jobs = useAsync(() => api.jobs(), []);
	const running = (jobs.data ?? []).some(job => job.runningSince !== null);
	// A started run happens in the background, the list is refreshed until it ended
	useEffect(() => {
		if (!running) {
			return;
		}
		const timer = setInterval(jobs.reload, 1500);
		return () => clearInterval(timer);
	}, [running, jobs.reload]);
	
	return (
		<Card title="Scheduled jobs">
			<p className="muted small card-intro">Jobs run in their interval, counted from the end of the previous run. A job can be started by hand whether it is enabled or not.</p>
			{jobs.error && <ErrorBox error={jobs.error} onRetry={jobs.reload}/>}
			{!jobs.data ? <Spinner rows={2}/> : jobs.data.length === 0 ? <Empty title="No jobs"/> : jobs.data.map(job => (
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
