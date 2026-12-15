import {api} from '../api';
import {PageHeader} from '../components/ui';
import {VulnerabilityList} from '../components/vulnerabilities';
import {useAsync} from '../hooks';

/**
 * The known vulnerabilities of the package versions of every repository the caller can read.
 */
export function Vulnerabilities() {
	const repositories = useAsync(() => api.repositories(), []);
	return (
		<>
			<PageHeader
				title="Vulnerabilities"
				subtitle="Known vulnerabilities of the stored package versions from OSV.dev, the most severe first. Only the versions you can read are listed."
			/>
			<VulnerabilityList repositories={repositories.data}/>
		</>
	);
}
