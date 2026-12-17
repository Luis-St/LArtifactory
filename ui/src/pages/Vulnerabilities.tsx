import {api} from '../api';
import {JobStatus} from '../components/jobs';
import {PageHeader} from '../components/ui';
import {VulnerabilityList} from '../components/vulnerabilities';
import {useAsync} from '../hooks';
import {useSession} from '../session';
import {canAdminister} from '../types';

/**
 * The known vulnerabilities of the package versions of every repository the caller can read.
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
			{canAdminister(principal) && <div className="page-status"><JobStatus name="vulnerabilities" disabledHint="Versions are not scanned on a schedule."/></div>}
			<VulnerabilityList repositories={repositories.data}/>
		</>
	);
}
