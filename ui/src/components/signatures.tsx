import {type FormEvent, useState} from 'react';
import {api, ApiError} from '../api';
import {fileName, formatDate, isDigest, shortDigest} from '../format';
import {useAsync} from '../hooks';
import {useSession} from '../session';
import type {FileSignature, Repository, Signature, SignatureStatus, TrustedKey} from '../types';
import {Badge, Button, Card, CodeBlock, ConfirmDialog, CopyButton, ErrorBox, errorText, Field, Spinner} from './ui';
import {repositoryRef} from '../types';

const STATUS: Record<SignatureStatus, { label: string; tone: 'success' | 'danger' | 'warning' | 'neutral' }> = {
	valid: {label: 'valid', tone: 'success'},
	invalid: {label: 'invalid', tone: 'danger'},
	'unknown-key': {label: 'unknown key', tone: 'warning'},
	unsigned: {label: 'unsigned', tone: 'neutral'},
	unverified: {label: 'not verified', tone: 'neutral'},
};

const FORMATS: Record<string, string> = {openpgp: 'OpenPGP', cosign: 'cosign', notation: 'Notation', x509: 'Certificate'};

/** An OpenPGP fingerprint in groups of four as gpg shows it, other fingerprints (SHA-256 of a key or certificate) shortened. */
export function formatFingerprint(fingerprint: string): string {
	if (/^[0-9A-F]{40}$/.test(fingerprint)) {
		return fingerprint.match(/.{4}/g)!.join(' ');
	}
	return fingerprint.length > 24 ? `${fingerprint.slice(0, 16)}…${fingerprint.slice(-8)}` : fingerprint;
}

export function SignatureBadge({status, format}: { status: SignatureStatus; format?: string }) {
	const info = STATUS[status];
	const label = status === 'unverified' && format ? `signed (${FORMATS[format] ?? format}, not verified)` : info.label;
	return <Badge tone={info.tone}>{label}</Badge>;
}

/** Whether the repository can verify signatures, the trusted keys and the policy apply to it. */
export function verifiesSignatures(repository: Repository): boolean {
	return repository.type === 'oci' || ((repository.type === 'maven' || repository.type === 'pypi') && repository.kind === 'LOCAL');
}

function SignatureDetail({signature}: { signature: Signature | undefined }) {
	if (!signature) {
		return null;
	}
	return (
		<div className="small">
			{signature.keyFingerprint && <div className="mono" title={signature.keyFingerprint}>{formatFingerprint(signature.keyFingerprint)}</div>}
			{signature.signer && <div className="muted break">{signature.signer}</div>}
			{signature.detail && <div className="muted break">{signature.detail}</div>}
		</div>
	);
}

/** The signature of a file the card shows: the one with the overall status, whose key and detail describe the file best. */
function primary(file: FileSignature): Signature | undefined {
	return file.check?.signatures.find(signature => signature.status === file.check!.status) ?? file.check?.signatures[0];
}

/**
 * The signature status of the files of a version, nothing while the repository neither verifies nor signs.
 */
export function SignaturesCard({repository, packageName, version}: { repository: Repository; packageName: string; version: string }) {
	const signatures = useAsync(() => api.signatures(repositoryRef(repository), packageName, version), [repository.id, packageName, version]);
	if (signatures.error) {
		return <ErrorBox error={signatures.error} onRetry={signatures.reload}/>;
	}
	if (!signatures.data) {
		return null;
	}
	const {policy, files} = signatures.data;
	if (files.length === 0) {
		return null;
	}
	const intro = policy === 'require' ? `The repository only serves ${repository.type === 'oci' ? 'manifests' : 'files'} with a valid signature of a trusted key to readers.`
		: policy === 'verify' ? 'Signatures are verified against the trusted keys of the repository, files without a valid one are still served.'
			: 'The repository does not verify uploaded signatures.';
	return (
		<Card title="Signatures">
			<p className="muted small card-intro">{intro}</p>
			<div className="table-wrap">
				<table className="table table-compact">
					<thead>
					<tr>
						<th>{repository.type === 'oci' ? 'Manifest' : 'File'}</th>
						<th>Status</th>
						<th>Key</th>
					</tr>
					</thead>
					<tbody>
					{files.map(file => {
						const signature = primary(file);
						return (
							<tr key={file.path}>
								<td className="mono small break" title={file.path}>{isDigest(file.path) ? shortDigest(file.path) : fileName(file.path)}</td>
								<td>
									<div className="cell-inline">
										{file.check && <SignatureBadge status={file.check.status} format={signature?.format}/>}
										{file.check && file.check.signatures.length > 1 && <span className="muted small">{file.check.signatures.length} signatures</span>}
										{file.serverSigned && <Badge tone="accent" title="The server serves a signature made with its signing key">server signed</Badge>}
									</div>
								</td>
								<td><SignatureDetail signature={signature}/></td>
							</tr>
						);
					})}
					</tbody>
				</table>
			</div>
		</Card>
	);
}

/**
 * The public key the server signs the content of the repository with, nothing if it signs nothing.
 */
export function SigningKeyCard({repository}: { repository: Repository }) {
	const key = useAsync(() => api.signingKey(repositoryRef(repository)).catch(error => {
		if (error instanceof ApiError && error.status === 404) {
			return null;
		}
		throw error;
	}), [repository.id]);
	if (key.error) {
		return <ErrorBox error={key.error} onRetry={key.reload}/>;
	}
	if (!key.data) {
		return null;
	}
	const url = `${repository.url}/${key.data.path}`;
	return (
		<Card title="Signing key" actions={<CopyButton value={url} label="Copy url"/>}>
			<p className="muted small card-intro">
				{repository.type === 'debian' ? 'The server signs the indexes of this repository with this key, apt verifies them with it.'
					: 'The server signs the artifacts uploaded without a signature with this key, import it to verify them.'}
			</p>
			<dl className="details">
				<dt>Fingerprint</dt>
				<dd className="cell-inline"><code>{formatFingerprint(key.data.fingerprint)}</code><CopyButton value={key.data.fingerprint} iconOnly label="Copy fingerprint"/></dd>
				{key.data.signingFingerprint !== key.data.fingerprint && <>
					<dt>Signing subkey</dt>
					<dd><code>{formatFingerprint(key.data.signingFingerprint)}</code></dd>
				</>}
				<dt>User id</dt>
				<dd>{key.data.userIds.join(', ')}</dd>
				<dt>Created</dt>
				<dd>{formatDate(key.data.createdAt)}</dd>
				<dt>Url</dt>
				<dd className="mono break small">{url}</dd>
			</dl>
			<CodeBlock title="Public key" code={key.data.publicKey}/>
		</Card>
	);
}

const KEY_HINTS: Record<string, string> = {
	maven: 'An armored OpenPGP public key (gpg --export --armor), uploaded .asc files are verified against it',
	pypi: 'An armored OpenPGP public key (gpg --export --armor), the gpg_signature of uploads is verified against it',
	oci: 'A PEM public key of cosign (cosign.pub) or a PEM certificate of Notation, several keys may be pasted at once',
};

/**
 * The public keys the repository trusts for the verification of signatures, with a form to add and remove them.
 */
export function TrustedKeysCard({repository}: { repository: Repository }) {
	const {notify} = useSession();
	const keys = useAsync(() => api.trustedKeys(repositoryRef(repository)), [repository.id]);
	const [text, setText] = useState('');
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();
	const [removing, setRemoving] = useState<TrustedKey>();

	const add = async (event: FormEvent) => {
		event.preventDefault();
		setBusy(true);
		setError(undefined);
		try {
			const before = keys.data?.length ?? 0;
			const result = await api.addTrustedKeys(repositoryRef(repository), text);
			notify(result.length > before ? `${result.length - before} ${result.length - before === 1 ? 'key' : 'keys'} added` : 'The repository already trusts this key');
			setText('');
			keys.reload();
		} catch (e) {
			setError(errorText(e));
		} finally {
			setBusy(false);
		}
	};

	return (
		<Card title="Trusted keys">
			<p className="muted small card-intro">
				Signatures are verified against these keys while the signature policy is <code>verify</code> or <code>require</code>. A change verifies the files of the repository again.
			</p>
			{keys.error && <ErrorBox error={keys.error} onRetry={keys.reload}/>}
			{!keys.data ? <Spinner rows={2}/> : keys.data.length === 0 ? <p className="muted">The repository trusts no key yet.</p> : (
				<div className="table-wrap">
					<table className="table table-compact">
						<thead>
						<tr>
							<th>Fingerprint</th>
							<th>Kind</th>
							<th>User ids</th>
							<th>Expires</th>
							<th/>
						</tr>
						</thead>
						<tbody>
						{keys.data.map(key => (
							<tr key={key.fingerprint}>
								<td className="mono small" title={key.fingerprint}>{formatFingerprint(key.fingerprint)}</td>
								<td>{FORMATS[key.kind] ?? key.kind}</td>
								<td className="small break">{key.userIds.join(', ')}</td>
								<td className="small">{key.expiresAt && (key.expired ? <Badge tone="danger">expired {formatDate(key.expiresAt)}</Badge> : formatDate(key.expiresAt))}</td>
								<td className="actions"><Button small variant="ghost" className="danger-text" onClick={() => setRemoving(key)}>Remove</Button></td>
							</tr>
						))}
						</tbody>
					</table>
				</div>
			)}
			<form className="form" onSubmit={add}>
				<Field label="Add key" hint={KEY_HINTS[repository.type]}>
					<textarea value={text} onChange={event => setText(event.target.value)} rows={5} spellCheck={false}
							  placeholder={repository.type === 'oci' ? '-----BEGIN PUBLIC KEY-----' : '-----BEGIN PGP PUBLIC KEY BLOCK-----'}/>
				</Field>
				{error && <ErrorBox error={error}/>}
				<div><Button variant="primary" type="submit" disabled={busy || !text.trim()}>{busy ? 'Adding…' : 'Add key'}</Button></div>
			</form>
			{removing && (
				<ConfirmDialog
					title="Remove trusted key"
					message={<>Remove the key <code>{formatFingerprint(removing.fingerprint)}</code>{removing.userIds.length > 0 && <> of {removing.userIds[0]}</>}? Its signatures become signatures of an unknown key.</>}
					confirmLabel="Remove"
					onConfirm={async () => {
						await api.removeTrustedKey(repositoryRef(repository), removing.fingerprint);
						notify('Key removed');
						keys.reload();
					}}
					onClose={() => setRemoving(undefined)}
				/>
			)}
		</Card>
	);
}
