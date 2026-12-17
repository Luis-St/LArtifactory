import {api} from '../api';
import {JobBanner, JobRepositories, JobSection, useJobs} from '../components/jobs';
import {PageHeader} from '../components/ui';
import {VulnerabilityList} from '../components/vulnerabilities';
import {formatNumber} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import {canAdminister, type Job} from '../types';

const JOB = 'vulnerabilities';

/**
 * The known vulnerabilities of the package versions of every repository the caller can read, with the status of the scan for administrators.
 */
export function Vulnerabilities() {
	const {principal} = useSession();
	const repositories = useAsync(() => api.repositories(), []);
	return (
		<>
			<PageHeader
				title="Vulnerabilities"
				subtitle="Known vulnerabilities of the stored package versions from OSV.dev, the most severe first. Only the versions you can read are listed."
			/>
			{/* The job only exists for administrators, a failed scan would otherwise only show as a list that stays empty */}
			{canAdminister(principal) && <ScanStatus/>}
			<VulnerabilityList repositories={repositories.data}/>
		</>
	);
}

/**
 * The status of the scan above the findings, a failed or switched off scan would otherwise only show as a list that stays empty.
 * The scan itself is switched on, timed and started on the security settings.
 */
function ScanStatus() {
	const jobs = useJobs();
	const job = jobs.data?.find(candidate => candidate.name === JOB);
	return job ? <div className="page-status"><JobBanner job={job} link disabledHint="Versions are not scanned on a schedule."/></div> : null;
}

/**
 * The vulnerability scan with its switch, interval and facts, shown on the security settings next to the settings of the scan.
 */
export function VulnerabilityScanJob({job, onChanged}: { job: Job; onChanged: () => void }) {
	const findings = useAsync(() => api.vulnerabilities({}, {offset: 0, limit: 1}), [job.lastRun?.finishedAt]);
	return (
		<JobSection job={job} onChanged={onChanged} disabledHint="Versions are not scanned on a schedule."
					description="Looks up the known vulnerabilities of the stored versions and checks every version again after the rescan interval." facts={[
			{label: 'Repositories', value: <JobRepositories job={job} empty="None, switch it on in the settings of a repository"/>},
			{label: 'Open findings', value: findings.data ? <a className="link" href={href('vulnerabilities')}>{formatNumber(findings.data.total)}</a> : '…'},
			{label: 'Sent to OSV.dev', value: 'Names and versions of the scanned packages, private ones included.'},
		]}/>
	);
}
