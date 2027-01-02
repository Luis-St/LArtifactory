import {type FormEvent, useMemo, useState} from 'react';
import {api} from '../api';
import {isDigest, shortDigest} from '../format';
import {useAsync} from '../hooks';
import {versionHref, repositoryHref} from '../router';
import {useSession} from '../session';
import {includesLevel, type PromoteResult, type Repository, repositoryRef} from '../types';
import {Select} from './Select';
import {Button, ErrorBox, errorText, Field, Modal, Segmented, Spinner} from './ui';

/**
 * Copies or moves versions of a package, or a file or folder of a generic repository, into a local repository of the same type.
 * The targets are the local repositories the user can write to, a move is offered if the user may delete from a local source.
 */
export function PromoteDialog({repository, packageName, versions, selected, path, onClose, onPromoted}: {
	repository: Repository;
	packageName?: string;
	/** The versions that can be picked, a single version is promoted without a choice */
	versions?: string[];
	/** The versions picked when the dialog opens */
	selected?: string[];
	/** The file or folder of a generic repository */
	path?: string;
	onClose: () => void;
	onPromoted?: (result: PromoteResult) => void;
}) {
	const {notify} = useSession();
	const repositories = useAsync(() => api.repositories(), []);
	const targets = useMemo(() => (repositories.data ?? []).filter(entry => entry.type === repository.type && entry.kind === 'LOCAL' && entry.name !== repository.name && includesLevel(entry.access, 'WRITE')),
		[repositories.data, repository]);
	const [target, setTarget] = useState('');
	const [mode, setMode] = useState<'copy' | 'move'>('copy');
	const [picked, setPicked] = useState<string[]>(selected ?? versions ?? []);
	const [targetPath, setTargetPath] = useState(path ?? '');
	const [distribution, setDistribution] = useState('');
	const [component, setComponent] = useState('');
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();
	const [result, setResult] = useState<PromoteResult>();
	const canMove = repository.kind === 'LOCAL' && includesLevel(repository.access, 'DELETE');
	const generic = repository.type === 'generic';
	const label = (version: string) => isDigest(version) ? shortDigest(version) : version;
	const chosen = target || targets[0]?.name || '';

	const submit = async (event: FormEvent) => {
		event.preventDefault();
		setBusy(true);
		setError(undefined);
		try {
			const promoted = await api.promote(repositoryRef(repository), {
				target: chosen,
				mode,
				...(generic ? {path, targetPath: targetPath.trim() || undefined} : {packageName, versions: picked}),
				...(repository.type === 'debian' ? {distribution: distribution.trim() || undefined, component: component.trim() || undefined} : {}),
			});
			setResult(promoted);
			notify(promoted.changed ? `${mode === 'move' ? 'Moved' : 'Copied'} to ${promoted.target}` : `${promoted.target} already had the identical files`);
			onPromoted?.(promoted);
		} catch (e) {
			setError(errorText(e));
		} finally {
			setBusy(false);
		}
	};

	const subject = generic ? path : picked.length === 1 ? `${packageName} ${label(picked[0])}` : `${picked.length} versions of ${packageName}`;
	if (result) {
		const link = result.packageName && result.versions.length === 1 ? versionHref(result.target, result.packageName, result.versions[0])
			: result.packageName ? repositoryHref(result.target, 'packages', result.packageName) : `${repositoryHref(result.target)}?tab=files`;
		return (
			<Modal title="Promoted" onClose={onClose} footer={<>
				<Button onClick={onClose}>Close</Button>
				<a className="btn btn-primary" href={link} onClick={onClose}>Open in {result.target}</a>
			</>}>
				<p>
					{result.changed ? <>{result.mode === 'move' ? 'Moved' : 'Copied'} <strong>{subject}</strong> with {result.files} {result.files === 1 ? 'file' : 'files'} to <strong>{result.target}</strong>.</>
						: <><strong>{result.target}</strong> already had the identical files of <strong>{subject}</strong>, nothing changed.</>}
				</p>
			</Modal>
		);
	}
	return (
		<Modal title={`Promote ${generic ? (path?.includes('.') ? 'file' : 'folder') : picked.length > 1 ? 'versions' : 'version'}`} onClose={onClose}>
			{repositories.loading && !repositories.data ? <Spinner rows={3}/> : targets.length === 0 ? (
				<>
					<p className="muted">There is no other local {repository.type} repository you can write to.</p>
					<div className="modal-footer"><Button onClick={onClose}>Close</Button></div>
				</>
			) : (
				<form className="form" onSubmit={submit}>
					<p className="muted small">
						The files are recorded in the target without copying their content, the target serves them with its own indexes and metadata.
						{repository.kind === 'REMOTE' ? ' Only cached versions can be copied from a remote repository.' : ''}
					</p>
					{versions && versions.length > 1 && (
						<Field label="Versions" group>
							<div className="checkbox-list promote-versions">
								{versions.map(version => (
									<label key={version}>
										<input type="checkbox" checked={picked.includes(version)}
											   onChange={event => setPicked(current => event.target.checked ? [...current, version] : current.filter(entry => entry !== version))}/>
										<span className="mono ellipsis" title={version}>{label(version)}</span>
									</label>
								))}
							</div>
						</Field>
					)}
					<Field label="Target repository">
						<Select label="Target repository" value={chosen} onChange={setTarget}
								options={targets.map(entry => ({value: entry.name, label: entry.name, hint: entry.allowRedeploy ? 'redeploy allowed' : undefined}))}/>
					</Field>
					{canMove && (
						<Field label="Mode" group hint={mode === 'move' ? `The ${generic ? 'files are' : picked.length > 1 ? 'versions are' : 'version is'} deleted from ${repository.name} once copied.` : `${repository.name} keeps ${generic ? 'the files' : picked.length > 1 ? 'the versions' : 'the version'}.`}>
							<Segmented label="Mode" value={mode} onChange={setMode} options={[{id: 'copy', label: 'Copy'}, {id: 'move', label: 'Move'}]}/>
						</Field>
					)}
					{generic && (
						<Field label="Target path" hint="Where the file or folder is stored in the target, the same path by default">
							<input value={targetPath} onChange={event => setTargetPath(event.target.value)} placeholder={path}/>
						</Field>
					)}
					{repository.type === 'debian' && (
						<div className="form-row">
							<Field label="Distribution" hint={repository.kind === 'REMOTE' ? 'Required, a cached package belongs to no distribution' : 'Empty keeps the distribution'}>
								<input value={distribution} onChange={event => setDistribution(event.target.value)} placeholder="stable" required={repository.kind === 'REMOTE'}/>
							</Field>
							<Field label="Component" hint="Empty keeps the component">
								<input value={component} onChange={event => setComponent(event.target.value)} placeholder="main"/>
							</Field>
						</div>
					)}
					{error && <ErrorBox error={error}/>}
					<div className="modal-footer">
						<Button onClick={onClose} disabled={busy}>Cancel</Button>
						<Button variant="primary" type="submit" disabled={busy || !chosen || (!generic && picked.length === 0)}>
							{busy ? 'Promoting…' : `${mode === 'move' ? 'Move' : 'Copy'} to ${chosen}`}
						</Button>
					</div>
				</form>
			)}
		</Modal>
	);
}
