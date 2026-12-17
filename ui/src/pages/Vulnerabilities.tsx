import {api} from '../api';
import {JobRepositories, JobSection, useJobs} from '../components/jobs';
import {PageHeader} from '../components/ui';
import {VulnerabilityList} from '../components/vulnerabilities';
import {formatNumber} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import {canAdminister} from '../types';

const JOB = 'vulnerabilities';

/**
 * The known vulnerabilities of the package versions of every repository the caller can read, and the scan that finds them for administrators.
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
			{canAdminister(principal) && <ScanJob/>}
			<VulnerabilityList repositories={repositories.data}/>
		</>
	);
}

function ScanJob() {
	const jobs = useJobs();
	const job = jobs.data?.find(candidate => candidate.name === JOB);
	const findings = useAsync(() => api.vulnerabilities({}, {offset: 0, limit: 1}), [job?.lastRun?.finishedAt]);
	if (!job) {
		return null;
	}
	return (
		<div className="page-status">
			<JobSection job={job} onChanged={jobs.reload} disabledHint="Versions are not scanned on a schedule."
						description="Looks up the known vulnerabilities of the stored versions and checks every version again after the rescan interval." facts={[
				{label: 'Repositories', value: <JobRepositories job={job} empty="None, switch it on in the settings of a repository"/>},
				{label: 'Open findings', value: findings.data ? formatNumber(findings.data.total) : '…'},
				{label: 'Sent to OSV.dev', value: <>Names and versions of the scanned packages, private ones included. <a className="link" href={href('settings', 'security')}>Scan settings</a></>},
			]}/>
		</div>
	);
}
