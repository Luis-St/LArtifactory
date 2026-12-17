import {IntegrityProblems} from '../components/integrity';
import {JobStatus} from '../components/jobs';
import {PageHeader} from '../components/ui';
import {href} from '../router';

/**
 * The files of all repositories whose stored content the integrity check found damaged, administrators only.
 */
export function Integrity() {
	return (
		<>
			<PageHeader title="Storage integrity" crumbs={[{label: 'Storage', href: href('storage')}, {label: 'Integrity'}]}
						subtitle="Files whose stored content no longer matches its checksum or size."/>
			<div className="stack">
				<JobStatus name="integrity" disabledHint="The list below is not updated."/>
				<IntegrityProblems/>
			</div>
		</>
	);
}
