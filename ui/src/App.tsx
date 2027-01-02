import {useEffect} from 'react';
import {ErrorBoundary} from './components/ErrorBoundary';
import {Layout} from './components/Layout';
import {Button, Empty, ErrorBox} from './components/ui';
import {Account} from './pages/Account';
import {Artifacts} from './pages/Artifacts';
import {Audit} from './pages/Audit';
import {Groups} from './pages/Groups';
import {Integrity} from './pages/Integrity';
import {BackupAutomatic, BackupImport, BackupManual} from './pages/Backup';
import {Login} from './pages/Login';
import {Overview} from './pages/Overview';
import {PackageDetail} from './pages/PackageDetail';
import {PasswordReset} from './pages/PasswordReset';
import {VersionDetail} from './pages/VersionDetail';
import {Permissions} from './pages/Permissions';
import {Repositories} from './pages/Repositories';
import {RepositoryDetail} from './pages/RepositoryDetail';
import {RepositoryCleanup, SecuritySettings, Settings, StorageSettings} from './pages/Settings';
import {jobHref} from './components/jobs';
import {Storage} from './pages/Storage';
import {Tokens} from './pages/Tokens';
import {Upload} from './pages/Upload';
import {Users} from './pages/Users';
import {Vulnerabilities} from './pages/Vulnerabilities';
import {Notifications} from './pages/Notifications';
import {Webhooks} from './pages/Webhooks';
import {href, useRoute} from './router';
import {SessionProvider} from './session';
import {canAdminister, type Principal, REPOSITORY_TYPES, type RepositoryType, repositoryRef} from './types';

export function App() {
	const {segments} = useRoute();
	// The link of a reset mail opens this page whether or not someone is signed in on this browser
	if (segments[0] === 'reset-password') {
		return <SessionProvider>{() => <PasswordReset/>}</SessionProvider>;
	}
	return (
		<SessionProvider>
			{({ready, principal, guest, unreachable, retry}) => (unreachable ? <Unreachable error={unreachable} onRetry={retry}/>
				: !ready ? <div className="login"/> : principal || guest ? <Routes principal={principal}/> : <Login/>)}
		</SessionProvider>
	);
}

/**
 * Replaces the current address with the new place of a moved page, the old address is not kept in the history so going back does not bounce.
 */
function Redirect({to, params}: { to: string; params: URLSearchParams }) {
	const query = params.toString();
	const target = query ? `${to}?${query}` : to;
	useEffect(() => window.location.replace(target), [target]);
	return null;
}

/**
 * Shown while the stored session can not be checked, the server is restarting or unreachable. The session is kept and checked again on retry.
 */
function Unreachable({error, onRetry}: { error: Error; onRetry: () => void }) {
	return (
		<div className="login">
			<div className="stack">
				<ErrorBox error={`The server can not be reached right now (${error.message}). You are still signed in.`}/>
				<div><Button variant="primary" onClick={onRetry}>Try again</Button></div>
			</div>
		</div>
	);
}

/**
 * The pages of one repository, its first two segments are its type and its name.
 */
function RepositoryPage({segments, params}: { segments: string[]; params: URLSearchParams }) {
	const [type, name, sub, subId, detail, detailId] = segments;
	if (!name || !REPOSITORY_TYPES.includes(type as RepositoryType)) {
		return <Empty title="Repository not found"><a className="link" href={href('repositories')}>Back to the repositories</a></Empty>;
	}
	const reference = repositoryRef({type, name});
	if (sub === 'packages' && subId) {
		return detail === 'versions' && detailId ? <VersionDetail key={`${reference}/${subId}/${detailId}`} reference={reference} packageName={subId} version={detailId}/>
			: <PackageDetail key={`${reference}/${subId}`} reference={reference} packageName={subId} params={params}/>;
	}
	return sub === 'upload' ? <Upload key={reference} reference={reference}/> : <RepositoryDetail key={reference} reference={reference} params={params}/>;
}

function Routes({principal}: { principal: Principal | null }) {
	const admin = canAdminister(principal);
	const {segments, params} = useRoute();
	const [section = '', id] = segments;
	const type = REPOSITORY_TYPES.includes(id as RepositoryType) ? (id as RepositoryType) : undefined;
	
	let page;
	switch (section) {
		case '':
			page = <Overview/>;
			break;
		case 'artifacts':
			page = <Artifacts type={type}/>;
			break;
		case 'repositories':
			page = id ? <RepositoryPage segments={segments.slice(1)} params={params}/> : <Repositories/>;
			break;
		case 'vulnerabilities':
			page = <Vulnerabilities/>;
			break;
		case 'integrity':
			// The integrity page moved below the storage, old bookmarks are sent there
			page = <Redirect to={href('storage', 'integrity')} params={params}/>;
			break;
		case 'backup':
			// The backup page was split into sub pages, the old address opens the manual backups
			page = !admin ? null : id === 'manual' ? <BackupManual/> : id === 'import' ? <BackupImport/> : id === 'automatic' ? <BackupAutomatic/>
				: id ? null : <Redirect to={href('backup', 'manual')} params={params}/>;
			break;
		case 'users':
			page = admin ? <Users/> : null;
			break;
		case 'groups':
			page = admin ? <Groups/> : null;
			break;
		case 'permissions':
			page = admin ? <Permissions params={params}/> : null;
			break;
		case 'tokens':
			page = principal ? <Tokens params={params}/> : null;
			break;
		case 'notifications':
			page = principal ? <Notifications/> : null;
			break;
		case 'webhooks':
			page = admin ? <Webhooks/> : null;
			break;
		case 'storage':
			page = !admin ? null : id === 'integrity' ? <Integrity/> : id === 'settings' ? <StorageSettings/> : id ? null : <Storage/>;
			break;
		case 'audit':
			page = admin ? <Audit/> : null;
			break;
		case 'settings':
			// The page of the scheduled jobs was removed, every job lives on the page of its feature, a link to a job is sent there
			page = !admin ? null : id === 'security' ? <SecuritySettings/> : id === 'cleanup' ? <RepositoryCleanup/>
				: id === 'jobs' ? <Redirect to={params.get('job') ? jobHref(params.get('job')!) : href('settings')} params={new URLSearchParams()}/> : id ? null : <Settings/>;
			break;
		case 'account':
			page = principal ? <Account/> : null;
			break;
	}
	
	return (
		<Layout section={section} path={segments.join('/')} type={type}>
			{/* Keyed by the path so every page change fades in, query changes (tabs, filters) keep the page */}
			<div className="page" key={segments.join('/')}>
				<ErrorBoundary>
					{page ?? <Empty title="Page not found"><a className="link" href={href()}>Back to the overview</a></Empty>}
				</ErrorBoundary>
			</div>
		</Layout>
	);
}
