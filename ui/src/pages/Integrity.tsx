import {api} from '../api';
import {IntegrityProblems} from '../components/integrity';
import {JobRepositories, JobSection, useJobs} from '../components/jobs';
import {ErrorBox, PageHeader, Spinner} from '../components/ui';
import {formatNumber} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';

const JOB = 'integrity';

/**
 * The integrity check and the files of all repositories whose stored content it found damaged, administrators only.
 */
export function Integrity() {
	const jobs = useJobs();
	const job = jobs.data?.find(candidate => candidate.name === JOB);
	// The coverage changes with every run, it is loaded again once a run ended
	const coverage = useAsync(() => api.integrityCoverage(), [job?.lastRun?.finishedAt, job?.repositories.length]);
	const data = coverage.data;
	const share = data && data.files > 0 ? Math.floor((data.checked / data.files) * 100) : null;
	return (
		<>
			<PageHeader title="Storage integrity" crumbs={[{label: 'Storage', href: href('storage')}, {label: 'Integrity'}]}
						subtitle="Files whose stored content no longer matches its checksum or size."/>
			<div className="stack">
				{jobs.error && <ErrorBox error={jobs.error} onRetry={jobs.reload}/>}
				{!job ? !jobs.error && <Spinner rows={2}/> : (
					<JobSection job={job} onChanged={jobs.reload} disabledHint="The list below is not updated."
								description="Reads the stored files again and compares them with their checksum and size, the least recently checked first." facts={[
						{label: 'Repositories', value: <JobRepositories job={job} empty="None, switch it on in the settings of a repository"/>},
						{
							label: data ? `Checked in the last ${data.reverifyDays} days` : 'Checked',
							value: !data ? '…' : <>{formatNumber(data.checked)} of {formatNumber(data.files)} files{share !== null && <span className="muted"> ({share} %)</span>}</>,
						},
						{label: 'Damaged files', value: !data ? '…' : data.problems > 0 ? <span className="danger-text">{formatNumber(data.problems)}, listed below</span> : 'None'},
					]}/>
				)}
				<IntegrityProblems/>
			</div>
		</>
	);
}
