import {IntegrityProblems} from '../components/integrity';
import {PageHeader} from '../components/ui';

/**
 * The files of all repositories whose stored content the integrity check found damaged, administrators only.
 */
export function Integrity() {
	return (
		<>
			<PageHeader
				title="Storage integrity"
				subtitle="Files whose stored content no longer matches the checksum or the size they were stored with, found by the integrity check."
			/>
			<IntegrityProblems/>
		</>
	);
}
