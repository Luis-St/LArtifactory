import {useEffect, useState} from 'react';
import {api} from '../api';
import {Icon} from '../components/icons';
import {IntegrityProblems} from '../components/integrity';
import {Badge, Button, errorText, PageHeader, Spinner} from '../components/ui';
import {formatDate, formatRelative} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';

/** The job that reads the stored files again. */
const JOB = 'integrity';

/**
 * The files of all repositories whose stored content the integrity check found damaged, administrators only.
 */
export function Integrity() {
	return (
		<>
			<PageHeader title="Storage integrity" crumbs={[{label: 'Storage', href: href('storage')}, {label: 'Integrity'}]}
						subtitle="Files whose stored content no longer matches its checksum or size."/>
			<div className="stack">
				<CheckStatus/>
				<IntegrityProblems/>
			</div>
		</>
	);
}

/**
 * Whether the integrity check runs, when it ran and when it runs next, with the switch and a run by hand, so the list can be judged without opening the settings.
 */
function CheckStatus() {
	const {notify} = useSession();
	const jobs = useAsync(() => api.jobs(), []);
	const [working, setWorking] = useState(false);
	const job = jobs.data?.find(candidate => candidate.name === JOB);
	const running = job?.runningSince != null;
	useEffect(() => {
		if (!running) {
			return;
		}
		const timer = setInterval(jobs.reload, 2000);
		return () => clearInterval(timer);
	}, [running, jobs.reload]);
	if (!job) {
		return jobs.error ? null : <Spinner rows={1}/>;
	}
	const act = async (action: () => Promise<unknown>, message: string) => {
		setWorking(true);
		try {
			await action();
			notify(message);
			jobs.reload();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setWorking(false);
		}
	};
	const run = job.lastRun;
	return (
		<div className={`notice small integrity-status${job.enabled ? '' : ' notice-warning'}`}>
			<span className="cell-inline">
				{running ? <Badge tone="accent">running</Badge> : job.enabled ? <Badge tone="success">enabled</Badge> : <Badge tone="warning">disabled</Badge>}
				<span>
					{!job.enabled ? 'The integrity check does not run, the list is not updated.'
						: running ? `Running since ${formatRelative(job.runningSince!)}.`
							: `${run ? `Last run ${formatRelative(run.finishedAt)}${run.success ? '' : ' failed'}` : 'Never ran'}${job.nextRunAt ? `, next ${formatRelative(job.nextRunAt)}` : ''}.`}
				</span>
				{run && <span className="muted" title={formatDate(run.finishedAt)}>{run.error ?? run.summary}</span>}
			</span>
			<span className="row-actions">
				{!job.enabled && <Button small variant="primary" disabled={working} onClick={() => act(() => api.updateSettings({[job.enabledSetting]: true}), 'Integrity check enabled')}>Enable</Button>}
				<Button small disabled={working || running} onClick={() => act(() => api.runJob(JOB), 'Integrity check started')}><Icon name="play" size={14}/>Run now</Button>
				<a className="link" href={href('storage', 'settings')}>Settings</a>
			</span>
		</div>
	);
}
