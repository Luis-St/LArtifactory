import {useState} from 'react';
import {api} from '../api';
import {fileName, formatBytes, formatDate, formatNumber, formatRelative} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import type {IntegrityKind, IntegrityProblem, Repository} from '../types';
import {Pagination, useServerPaging} from './paging';
import {Select} from './Select';
import {Badge, Button, ConfirmDialog, Empty, ErrorBox, errorText, Spinner} from './ui';

const KINDS: Record<IntegrityKind, { label: string; tone: 'danger' | 'warning' }> = {
	missing: {label: 'missing', tone: 'danger'},
	unreadable: {label: 'unreadable', tone: 'danger'},
	size: {label: 'wrong size', tone: 'warning'},
	digest: {label: 'wrong checksum', tone: 'warning'},
};

const KIND_FILTERS: { value: '' | IntegrityKind; label: string }[] = [
	{value: '', label: 'All problems'},
	{value: 'missing', label: 'Missing'},
	{value: 'unreadable', label: 'Unreadable'},
	{value: 'size', label: 'Wrong size'},
	{value: 'digest', label: 'Wrong checksum'},
];

/** What is wrong with the content of a file. */
function describe(problem: IntegrityProblem): string {
	switch (problem.kind) {
		case 'missing':
			return 'The stored content does not exist.';
		case 'unreadable':
			return 'The stored content can not be read.';
		case 'size':
			return `The stored content has ${formatBytes(problem.actualSize ?? 0)} instead of ${formatBytes(problem.expectedSize)}.`;
		default:
			return `The stored content has the checksum ${(problem.actualSha256 ?? '').slice(0, 12)} instead of ${problem.sha256.slice(0, 12)}.`;
	}
}

/**
 * The files the integrity check found damaged, of one repository or of all, with the repairs that apply to each of them.
 */
export function IntegrityProblems({repository}: { repository?: Repository }) {
	const {notify} = useSession();
	const [kind, setKind] = useState<'' | IntegrityKind>('');
	const [busy, setBusy] = useState<string>();
	const [deleting, setDeleting] = useState<IntegrityProblem>();
	const {offset, limit, paging} = useServerPaging([repository?.name, kind]);
	const page = useAsync(() => api.integrityProblems({repository: repository?.name, kind: kind || undefined}, {offset, limit}), [repository?.name, kind, offset, limit]);

	const repair = async (problem: IntegrityProblem, action: 'verify' | 'refetch' | 'delete') => {
		setBusy(`${problem.repository}/${problem.path}`);
		try {
			const result = await api.repairIntegrity(problem.repository, problem.path, action);
			notify(result.problem ? `${fileName(problem.path)} is still ${KINDS[result.problem.kind].label}` : action === 'delete' ? `${fileName(problem.path)} deleted` : `${fileName(problem.path)} is intact`,
				result.problem ? 'error' : undefined);
			page.reload();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setBusy(undefined);
		}
	};

	return (
		<>
			<div className="toolbar">
				<Select label="Problem" value={kind} onChange={setKind} options={KIND_FILTERS}/>
				<div className="toolbar-spacer"/>
				{page.data && <span className="muted small">{formatNumber(page.data.total)} {page.data.total === 1 ? 'damaged file' : 'damaged files'}</span>}
			</div>
			{page.error && <ErrorBox error={page.error} onRetry={page.reload}/>}
			{!page.data ? (!page.error && <Spinner/>) : page.data.total === 0 ? (
				<Empty title="No damaged files">The integrity check found no problems. It reads the stored files again once it is enabled in the settings of the instance and of the repository.</Empty>
			) : (
				<div className={`table-wrap${page.loading ? ' loading' : ''}`}>
					<table className="table">
						<thead>
						<tr>
							<th>File</th>
							{!repository && <th>Repository</th>}
							<th>Problem</th>
							<th>Found</th>
							<th/>
						</tr>
						</thead>
						<tbody>
						{page.data.rows.map(problem => {
							const key = `${problem.repository}/${problem.path}`;
							return (
								<tr key={key}>
									<td>
										<div className="name break">{problem.path}</div>
										<div className="muted small">{describe(problem)}</div>
									</td>
									{!repository && <td className="nowrap"><a className="link" href={`${href('repositories', problem.repository)}?tab=integrity`}>{problem.repository}</a></td>}
									<td className="shrink"><Badge tone={KINDS[problem.kind].tone}>{KINDS[problem.kind].label}</Badge></td>
									<td className="muted small nowrap" title={`Found ${formatDate(problem.detectedAt)}, confirmed ${formatDate(problem.checkedAt)}`}>{formatRelative(problem.detectedAt)}</td>
									<td className="actions nowrap">
										<Button small variant="ghost" disabled={busy === key} onClick={() => repair(problem, 'verify')} title="Read the file again">Verify</Button>
										{problem.refetchable && <Button small variant="ghost" disabled={busy === key} onClick={() => repair(problem, 'refetch')} title="Fetch the file from the upstream again">Fetch again</Button>}
										<Button small variant="ghost" className="danger-text" disabled={busy === key} onClick={() => setDeleting(problem)}>Delete</Button>
									</td>
								</tr>
							);
						})}
						</tbody>
					</table>
					<Pagination paging={paging(page.data.total)} noun="files"/>
				</div>
			)}
			{deleting && (
				<ConfirmDialog
					title="Delete damaged file"
					message={<>Delete <strong>{deleting.path}</strong> from <strong>{deleting.repository}</strong>? {deleting.refetchable ? 'The next request fetches it from the upstream again.' : 'Clients depending on it will break until it is uploaded again.'}</>}
					onConfirm={() => repair(deleting, 'delete')}
					onClose={() => setDeleting(undefined)}
				/>
			)}
		</>
	);
}
