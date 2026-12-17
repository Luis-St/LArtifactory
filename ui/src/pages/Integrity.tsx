import {IntegrityProblems} from '../components/integrity';
import {PageHeader} from '../components/ui';
import {href} from '../router';

/**
 * The files of all repositories whose stored content the integrity check found damaged, administrators only.
 */
export function Integrity() {
	return (
		<>
			<PageHeader
				title="Storage integrity"
				crumbs={[{label: 'Storage', href: href('storage')}, {label: 'Integrity'}]}
				subtitle={<>Files whose stored content no longer matches the checksum or the size they were stored with, found by the integrity check.
					The check and its read rate are configured in the <a className="link" href={href('storage', 'settings')}>storage settings</a>.</>}
			/>
			<IntegrityProblems/>
		</>
	);
}
