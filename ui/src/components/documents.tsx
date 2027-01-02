import {useState} from 'react';
import {api} from '../api';
import {useAsync} from '../hooks';
import type {PackageDocument, Repository} from '../types';
import {Markdown} from './markdown';
import {Card, ErrorBox, Spinner, Tabs} from './ui';
import {repositoryRef} from '../types';

type DocumentTab = 'readme' | 'license';

/**
 * The README and the LICENSE of a version, or of a folder of a generic repository. Nothing is shown while the server found neither.
 */
export function DocumentsCard({repository, target}: { repository: Repository; target: { packageName: string; version: string } | { path: string } }) {
	const key = 'path' in target ? `path:${target.path}` : `${target.packageName}@${target.version}`;
	const documents = useAsync(() => api.documents(repositoryRef(repository), target), [repository.id, key]);
	const [tab, setTab] = useState<DocumentTab>('readme');

	if (documents.error) {
		return <ErrorBox error={documents.error} onRetry={documents.reload}/>;
	}
	if (!documents.data) {
		return documents.loading ? <Card title="README"><Spinner rows={3}/></Card> : null;
	}
	const {readme, license} = documents.data;
	if (!readme && !license) {
		return null;
	}
	const active: DocumentTab = tab === 'license' && license ? 'license' : readme ? 'readme' : 'license';
	const document = active === 'readme' ? readme! : license!;
	const tabs = [
		...(readme ? [{id: 'readme' as DocumentTab, label: readme.name}] : []),
		...(license ? [{id: 'license' as DocumentTab, label: license.name === 'License' ? 'License' : license.name}] : []),
	];
	return (
		<Card className="card-flush documents-card" title={tabs.length > 1 ? undefined : document.name}>
			{tabs.length > 1 && <div className="documents-tabs"><Tabs tabs={tabs} active={active} onChange={setTab}/></div>}
			<div className="documents-body">
				<DocumentView document={document}/>
			</div>
		</Card>
	);
}

function DocumentView({document}: { document: PackageDocument }) {
	return (
		<>
			{document.format === 'markdown' ? <Markdown source={document.content}/> : <pre className="document-text">{document.content}</pre>}
			{document.truncated && <p className="muted small document-truncated">The file is longer, only its beginning is shown.</p>}
		</>
	);
}
