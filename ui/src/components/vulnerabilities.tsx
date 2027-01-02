import {type ReactNode, useEffect, useState} from 'react';
import {api} from '../api';
import {formatDate, formatNumber, formatRelative, isDigest, shortDigest} from '../format';
import {useAsync} from '../hooks';
import {versionHref, repositoryHref} from '../router';
import {useSession} from '../session';
import {canAdminister, type Repository, SCANNED_TYPES, type Severity, type VulnerabilityFinding, type VulnerabilitySummary, repositoryRef} from '../types';
import {Pagination, useServerPaging} from './paging';
import {Select} from './Select';
import {Badge, Button, Card, Empty, ErrorBox, errorText, SearchField, Spinner, Toggle, TYPE_INFO} from './ui';

const TONES: Record<Severity, 'danger' | 'warning' | 'neutral'> = {critical: 'danger', high: 'danger', medium: 'warning', low: 'neutral', unknown: 'neutral'};

/** The page of a vulnerability on osv.dev. */
export function osvUrl(id: string): string {
	return `https://osv.dev/vulnerability/${encodeURIComponent(id)}`;
}

/** Whether the versions of the repository are scanned or, for a virtual repository, those of its members. */
export function showsVulnerabilities(repository: Pick<Repository, 'type'>): boolean {
	return SCANNED_TYPES.includes(repository.type);
}

export function SeverityBadge({severity, score, vector}: { severity: Severity; score?: number | null; vector?: string | null }) {
	return <Badge tone={TONES[severity]} className={`severity severity-${severity}`} title={vector ?? undefined}>{severity}{score != null ? ` ${score.toFixed(1)}` : ''}</Badge>;
}

function breakdown(summary: VulnerabilitySummary): string {
	return (['critical', 'high', 'medium', 'low', 'unknown'] as const).filter(severity => summary[severity] > 0).map(severity => `${summary[severity]} ${severity}`).join(', ');
}

/**
 * The number of open vulnerabilities in the color of the highest severity, nothing for a version that was not scanned or has none.
 */
export function VulnerabilityBadge({summary}: { summary: VulnerabilitySummary | null | undefined }) {
	if (!summary || summary.total === 0 || !summary.highest) {
		return null;
	}
	return (
		<Badge tone={TONES[summary.highest]} className="vulnerability-badge" title={`${breakdown(summary)}, scanned ${formatRelative(summary.scannedAt)}`}>
			{summary.total} {summary.total === 1 ? 'vulnerability' : 'vulnerabilities'}
		</Badge>
	);
}

/** The aliases of a finding, the CVEs first. */
/**
 * A package name that may wrap after the colon of a Maven coordinate, so group and artifact stay whole instead of breaking inside a word.
 */
function breakAfterColon(name: string): ReactNode {
	const index = name.indexOf(':');
	return index < 0 ? name : <>{name.substring(0, index + 1)}<wbr/>{name.substring(index + 1)}</>;
}

function Aliases({aliases}: { aliases: string[] }) {
	const sorted = [...aliases].sort((a, b) => Number(b.startsWith('CVE-')) - Number(a.startsWith('CVE-')) || a.localeCompare(b));
	return <>{sorted.map(alias => <span key={alias} className="muted small nowrap alias">{alias}</span>)}</>;
}

/**
 * The vulnerabilities of a version with their references, nothing while the repository does not scan its versions.
 */
export function VulnerabilitiesCard({repository, packageName, version}: { repository: Repository; packageName: string; version: string }) {
	const {principal, notify} = useSession();
	const result = useAsync(() => api.versionVulnerabilities(repositoryRef(repository), packageName, version), [repository.id, packageName, version]);
	const [data, setData] = useState(result.data);
	const [scanning, setScanning] = useState(false);
	useEffect(() => setData(result.data), [result.data]);
	if (!showsVulnerabilities(repository)) {
		return null;
	}
	if (result.error) {
		return <ErrorBox error={result.error} onRetry={result.reload}/>;
	}
	if (!data) {
		return null;
	}
	if (!data.scanned && data.findings.length === 0) {
		return null;
	}
	const open = data.findings.filter(finding => finding.resolvedAt === null);
	const resolved = data.findings.filter(finding => finding.resolvedAt !== null);
	const scan = async () => {
		setScanning(true);
		try {
			setData(await api.scanVulnerabilities(repositoryRef(repository), packageName, version));
			notify('Version scanned');
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setScanning(false);
		}
	};
	return (
		<Card title={<>Vulnerabilities {open.length > 0 && <span className="tab-count">{open.length}</span>}</>}
			  actions={canAdminister(principal) && data.scanned && <Button small onClick={scan} disabled={scanning}>{scanning ? 'Scanning…' : 'Scan now'}</Button>}>
			<p className="muted small card-intro">
				{data.scannedAt ? <>Known vulnerabilities from <a className="link" href="https://osv.dev" target="_blank" rel="noopener noreferrer nofollow">OSV.dev</a>, scanned {formatRelative(data.scannedAt)}{data.ecosystem ? ` in the ecosystem ${data.ecosystem}` : ''}.</>
					: data.ecosystem === null && data.scannedAt === null ? 'The version was not scanned yet.' : 'The version can not be scanned.'}
				{data.minSeverity !== 'all' && <> Vulnerabilities below {data.minSeverity} are not shown.</>}
			</p>
			{data.scannedAt && data.ecosystem === null && <p className="muted small">Nothing in this version is known to OSV, e.g. an image without a package database or a Debian package of a distribution without a known release.</p>}
			{data.scannedAt && open.length === 0 && data.ecosystem !== null && <p className="muted">No known vulnerabilities.</p>}
			{data.findings.length > 0 && (
				<div className="table-wrap">
					<table className="table table-compact">
						<thead>
						<tr>
							<th>Vulnerability</th>
							<th>Severity</th>
							<th>Summary</th>
							<th>Fixed in</th>
							<th>Reported</th>
						</tr>
						</thead>
						<tbody>
						{[...open, ...resolved].map(finding => (
							<tr key={`${finding.repository}/${finding.id}`} className={finding.resolvedAt ? 'resolved' : undefined}>
								<td>
									<div className="vulnerability-id">
										<a className="link mono small" href={osvUrl(finding.id)} target="_blank" rel="noopener noreferrer nofollow">{finding.id}</a>
										<Aliases aliases={finding.aliases}/>
									</div>
								</td>
								<td className="shrink"><SeverityBadge severity={finding.severity} score={finding.score} vector={finding.vector}/></td>
								<td className="small">
									<div>{finding.summary}</div>
									{finding.component && <div className="muted">In: {finding.component}</div>}
									{finding.affected && <div className="muted">Affected: {finding.affected}</div>}
									{finding.references.length > 0 && (
										<div className="reference-links">
											{finding.references.slice(0, 5).map(reference => (
												<a key={reference.url} className="link small" href={reference.url} target="_blank" rel="noopener noreferrer nofollow" title={reference.url}>{reference.type.toLowerCase()}</a>
											))}
										</div>
									)}
								</td>
								<td className="small">{finding.fixed.join(', ')}</td>
								<td className="small muted nowrap" title={`First ${formatDate(finding.firstSeenAt)}, last ${formatDate(finding.lastSeenAt)}`}>
									{finding.resolvedAt ? <Badge tone="success">resolved {formatRelative(finding.resolvedAt)}</Badge> : formatRelative(finding.firstSeenAt)}
								</td>
							</tr>
						))}
						</tbody>
					</table>
				</div>
			)}
		</Card>
	);
}

const SEVERITY_FILTERS: { value: string; label: string }[] = [
	{value: '', label: 'All severities'},
	{value: 'low', label: 'Low and above'},
	{value: 'medium', label: 'Medium and above'},
	{value: 'high', label: 'High and above'},
	{value: 'critical', label: 'Critical'},
];

const STATES: { value: string; label: string }[] = [
	{value: 'open', label: 'Open'},
	{value: 'resolved', label: 'Resolved'},
	{value: 'all', label: 'Open and resolved'},
];

const LATEST_KEY = 'lartifactory.vulnerabilitiesLatest';

/** Whether only the findings of the latest versions are listed, which is the default. */
function readLatest(): boolean {
	try {
		return localStorage.getItem(LATEST_KEY) !== 'false';
	} catch {
		return true;
	}
}

/**
 * The findings of the readable repositories, or of one repository and for a virtual repository of its members, filtered and paged by the server.
 */
export function VulnerabilityList({repository, repositories}: { repository?: Repository; repositories?: Repository[] }) {
	const [selected, setSelected] = useState('');
	const [severity, setSeverity] = useState('');
	const [state, setState] = useState('open');
	const [latest, setLatest] = useState(readLatest);
	const changeLatest = (value: boolean) => {
		setLatest(value);
		try {
			localStorage.setItem(LATEST_KEY, String(value));
		} catch {
			// Storage unavailable, the choice only applies to this page
		}
	};
	const [search, setSearch] = useState('');
	const [query, setQuery] = useState('');
	useEffect(() => {
		const timer = setTimeout(() => setQuery(search.trim()), 250);
		return () => clearTimeout(timer);
	}, [search]);
	const scope = repository ? repositoryRef(repository) : selected;
	const {offset, limit, paging} = useServerPaging([scope, severity, state, query, latest]);
	const page = useAsync(() => api.vulnerabilities({repository: scope || undefined, severity: severity || undefined, state, q: query || undefined, latest: latest || undefined}, {offset, limit}),
		[scope, severity, state, query, latest, offset, limit]);
	const candidates = (repositories ?? []).filter(entry => showsVulnerabilities(entry));

	return (
		<>
			<div className="toolbar">
				<SearchField placeholder="Filter by package, component or id…" value={search} onChange={setSearch}/>
				{!repository && candidates.length > 0 && (
					<Select label="Repository" value={selected} onChange={setSelected} options={[{value: '', label: 'All repositories'},
						...candidates.map(entry => ({value: repositoryRef(entry), label: entry.name, hint: TYPE_INFO[entry.type].label + (entry.kind === 'LOCAL' ? '' : `, ${entry.kind.toLowerCase()}`)}))]}/>
				)}
				<Select label="Severity" value={severity} onChange={setSeverity} options={SEVERITY_FILTERS}/>
				<Select label="State" value={state} onChange={setState} options={STATES}/>
				<Toggle checked={latest} onChange={changeLatest} label="Latest versions only"/>
				<div className="toolbar-spacer"/>
				{page.data && <span className="muted small">{formatNumber(page.data.total)} {page.data.total === 1 ? 'finding' : 'findings'}</span>}
			</div>
			{repository?.kind === 'VIRTUAL' && <p className="muted small">A virtual repository shows the vulnerabilities of its members, the versions are scanned in the members.</p>}
			{page.error && <ErrorBox error={page.error} onRetry={page.reload}/>}
			{!page.data ? (!page.error && <Spinner/>) : page.data.total === 0 ? (
				<Empty title={state === 'resolved' ? 'No resolved vulnerabilities' : 'No known vulnerabilities'}>
					{query || severity ? 'No finding matches the filters.' : (latest ? 'Only the latest versions are shown. ' : '') + 'Versions are scanned once the vulnerability scan is enabled in the settings of the instance and of the repository.'}
				</Empty>
			) : (
				<div className={`table-wrap${page.loading ? ' loading' : ''}`}>
					<table className="table table-compact">
						<thead>
						<tr>
							<th>Vulnerability</th>
							<th>Severity</th>
							<th>Package</th>
							<th>Version</th>
							{!repository && <th>Repository</th>}
							<th>Summary</th>
							<th>Fixed in</th>
							<th>Reported</th>
						</tr>
						</thead>
						<tbody>
						{page.data.rows.map((finding: VulnerabilityFinding) => (
							<tr key={`${finding.repository}/${finding.packageName}/${finding.version}/${finding.id}`} className={finding.resolvedAt ? 'resolved' : undefined}>
								<td>
									<div className="vulnerability-id">
										<a className="link mono small" href={osvUrl(finding.id)} target="_blank" rel="noopener noreferrer nofollow">{finding.id}</a>
										<Aliases aliases={finding.aliases}/>
									</div>
								</td>
								<td className="shrink"><SeverityBadge severity={finding.severity} score={finding.score} vector={finding.vector}/></td>
								<td className="vulnerability-package"><a className="name strong" href={repositoryHref(finding.repository, 'packages', finding.packageName)}>{breakAfterColon(finding.packageName)}</a>
									{finding.component && <div className="muted small">in {finding.component}</div>}</td>
								<td className="nowrap"><a className="link mono small" href={versionHref(finding.repository, finding.packageName, finding.version)} title={finding.version}>{isDigest(finding.version) ? shortDigest(finding.version) : finding.version}</a></td>
								{!repository && (
									<td className="nowrap small">
										<a className="link" href={repositoryHref(finding.repository)}>{finding.repository}</a>
									</td>
								)}
								<td className="small">{finding.summary}</td>
								<td className="small">{finding.fixed.join(', ')}</td>
								<td className="small muted nowrap" title={`First ${formatDate(finding.firstSeenAt)}, last ${formatDate(finding.lastSeenAt)}`}>
									{finding.resolvedAt ? <Badge tone="success">resolved {formatRelative(finding.resolvedAt)}</Badge> : formatRelative(finding.firstSeenAt)}
								</td>
							</tr>
						))}
						</tbody>
					</table>
					<Pagination paging={paging(page.data.total)} noun="findings"/>
				</div>
			)}
		</>
	);
}
