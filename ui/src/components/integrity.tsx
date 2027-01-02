import {useEffect, useState} from 'react';
import {api} from '../api';
import {fileName, formatBytes, formatDate, formatNumber, formatRelative} from '../format';
import {useAsync} from '../hooks';
import {repositoryHref} from '../router';
import {useSession} from '../session';
import type {IntegrityKind, IntegrityProblem, Repository} from '../types';
import {Pagination, useServerPaging} from './paging';
import {Select} from './Select';
import {Badge, Button, ConfirmDialog, Empty, ErrorBox, errorText, SearchField, Spinner, TYPE_INFO} from './ui';
import {repositoryRef} from '../types';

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
	const [chosenRepository, setChosenRepository] = useState('');
	const [search, setSearch] = useState('');
	const [path, setPath] = useState('');
	const [busy, setBusy] = useState<string>();
	const [bulk, setBulk] = useState(false);
	const [deleting, setDeleting] = useState<IntegrityProblem>();
	// The global list can be narrowed to one repository, the list of a repository is already
	const repositories = useAsync(() => repository ? Promise.resolve([]) : api.repositories(), [repository?.id]);
	const scope = repository ? repositoryRef(repository) : chosenRepository || undefined;
	useEffect(() => {
		const timer = setTimeout(() => setPath(search.trim()), 250);
		return () => clearTimeout(timer);
	}, [search]);
	const filter = {repository: scope, kind: kind || undefined, path: path || undefined};
	const {offset, limit, paging} = useServerPaging([scope, kind, path]);
	const page = useAsync(() => api.integrityProblems(filter, {offset, limit}), [scope, kind, path, offset, limit]);
	const refetchable = (page.data?.rows ?? []).some(problem => problem.refetchable);

	// At most 100 problems per call, still damaged ones stay listed, so a second call would only read the same files again
	const repairAll = async (action: 'verify' | 'refetch') => {
		setBulk(true);
		try {
			const result = await api.repairAllIntegrity(filter, action);
			notify(`${formatNumber(result.repaired)} intact, ${formatNumber(result.damaged)} still damaged${result.failed > 0 ? `, ${formatNumber(result.failed)} failed` : ''}${result.skipped > 0 ? `, ${formatNumber(result.skipped)} skipped` : ''}`,
				result.damaged > 0 || result.failed > 0 ? 'error' : undefined);
			page.reload();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setBulk(false);
		}
	};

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
				<SearchField value={search} onChange={setSearch} placeholder="Search paths"/>
				{!repository && (
					<Select label="Repository" value={chosenRepository} onChange={setChosenRepository}
							options={[{value: '', label: 'All repositories'}, ...(repositories.data ?? []).filter(entry => entry.kind !== 'VIRTUAL').map(entry => ({value: repositoryRef(entry), label: entry.name, hint: TYPE_INFO[entry.type].label}))]}/>
				)}
				<Select label="Problem" value={kind} onChange={setKind} options={KIND_FILTERS}/>
				<div className="toolbar-spacer"/>
				{page.data && page.data.total > 0 && (
					<>
						<span className="muted small">{formatNumber(page.data.total)} {page.data.total === 1 ? 'damaged file' : 'damaged files'}</span>
						<Button small disabled={bulk} onClick={() => repairAll('verify')} title="Read the listed files again, at most 100 at once">{bulk ? 'Working…' : 'Verify all'}</Button>
						{refetchable && <Button small disabled={bulk} onClick={() => repairAll('refetch')} title="Fetch the listed cached files from their upstream again, at most 100 at once">Fetch all again</Button>}
					</>
				)}
			</div>
			{page.error && <ErrorBox error={page.error} onRetry={page.reload}/>}
			{!page.data ? (!page.error && <Spinner/>) : page.data.total === 0 ? (
				<Empty title="No damaged files"/>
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
									{!repository && <td className="nowrap"><a className="link" href={`${repositoryHref(problem.repository)}?tab=integrity`}>{problem.repository}</a></td>}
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
