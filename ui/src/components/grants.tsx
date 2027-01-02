import {type FormEvent, useState} from 'react';
import {api} from '../api';
import {Badge, Button, errorText, Segmented, TYPE_INFO} from './ui';
import {Select} from './Select';
import {useAsync} from '../hooks';
import {useSession} from '../session';
import {ACCESS_LEVELS, type AccessLevel, PATTERN_HINTS, type Permission, type Repository, type RepositoryType, sortRepositories, repositoryRef} from '../types';

export type SubjectKind = 'user' | 'group';

/**
 * Explains what a pattern of a grant matches in a repository of the type, or for all repositories when no type is known.
 */
export function PatternHint({type}: { type?: RepositoryType }) {
	return (
		<p className="muted small">
			{type ? <>A pattern restricts the grant to matching packages, in {TYPE_INFO[type].label} repositories it matches {PATTERN_HINTS[type].subject}, e.g. <code>{PATTERN_HINTS[type].example}</code>. </>
				: <>A pattern restricts the grant to matching packages: paths of files in Maven and generic repositories, package or image names in the others. </>}
			<code>*</code> matches within one path segment, <code>**</code> across segments. Without a pattern the grant covers the whole repository.
		</p>
	);
}

/**
 * The repository, pattern and level of a grant in one short label.
 */
export function grantLabel(permission: Permission): string {
	const repository = permission.repository === '*' ? 'All repositories' : permission.repository;
	return `${repository}${permission.pattern ? ` (${permission.pattern})` : ''} · ${permission.level}`;
}

/**
 * The user or group a grant belongs to.
 */
export function SubjectBadge({permission}: { permission: Permission }) {
	return permission.group
		? <span className="cell-inline"><Badge tone="accent" title="Group">group</Badge><strong>{permission.group}</strong></span>
		: <strong>{permission.username}</strong>;
}

/**
 * Grants a user or a group a level on a repository, optionally restricted to a pattern.
 *
 * @param repository A fixed repository, otherwise the repository is selected including all repositories (*)
 */
export function GrantForm({repository, initialKind = 'user', initialSubject = '', onGranted}: {
	repository?: Repository;
	initialKind?: SubjectKind;
	initialSubject?: string;
	onGranted: () => void;
}) {
	const {notify} = useSession();
	const users = useAsync(() => api.users(), []);
	const groups = useAsync(() => api.groups(), []);
	const repositories = useAsync(() => (repository ? Promise.resolve([repository]) : api.repositories()), [repository?.id]);
	const [kind, setKind] = useState<SubjectKind>(initialKind);
	const [subject, setSubject] = useState(initialSubject);
	const [target, setTarget] = useState(repository ? repositoryRef(repository) : '*');
	const [pattern, setPattern] = useState('');
	const [level, setLevel] = useState<AccessLevel>('READ');
	const [busy, setBusy] = useState(false);

	const type = repositories.data?.find(entry => repositoryRef(entry) === target)?.type;
	const grant = async (event: FormEvent) => {
		event.preventDefault();
		setBusy(true);
		try {
			await api.setPermission({repository: target, ...(kind === 'user' ? {username: subject} : {group: subject}), pattern: pattern.trim() || undefined, level});
			notify(`Granted ${level} on ${target === '*' ? 'all repositories' : target}${pattern.trim() ? ` (${pattern.trim()})` : ''} to ${kind === 'group' ? 'group ' : ''}${subject}`);
			setPattern('');
			onGranted();
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setBusy(false);
		}
	};
	const subjects = kind === 'user'
		? (users.data ?? []).filter(user => !user.admin).map(user => ({value: user.username, label: user.username}))
		: (groups.data ?? []).map(group => ({value: group.name, label: group.name, hint: `${group.members.length} ${group.members.length === 1 ? 'member' : 'members'}`}));

	return (
		<>
			<form className="inline-form" onSubmit={grant}>
				<Segmented<SubjectKind> label="Grant to" value={kind} onChange={value => {
					setKind(value);
					setSubject('');
				}} options={[{id: 'user', label: 'User', icon: 'user'}, {id: 'group', label: 'Group', icon: 'groups'}]}/>
				<Select label={kind === 'user' ? 'User' : 'Group'} placeholder={kind === 'user' ? 'Select user…' : 'Select group…'} value={subject} onChange={setSubject} options={subjects}/>
				{!repository && <Select label="Repository" value={target} onChange={setTarget} options={[
					{value: '*', label: 'All repositories (*)'},
					...sortRepositories(repositories.data ?? []).map(entry => ({value: repositoryRef(entry), label: entry.name, hint: TYPE_INFO[entry.type].label})),
				]}/>}
				<input value={pattern} onChange={event => setPattern(event.target.value)} placeholder={type ? `Pattern, e.g. ${PATTERN_HINTS[type].example.split(', ')[0]}` : 'Pattern (optional)'}
					   aria-label="Pattern" maxLength={256} className="input-pattern"/>
				<Select<AccessLevel> label="Level" value={level} onChange={setLevel} options={ACCESS_LEVELS.map(entry => ({value: entry, label: entry}))}/>
				<Button variant="primary" type="submit" disabled={busy || !subject}>Grant</Button>
			</form>
			<p className="muted small">READ downloads, WRITE publishes, tags and yanks, DELETE removes artifacts. Each level includes the lower ones, granting again with the same pattern replaces the level.</p>
			<PatternHint type={type}/>
		</>
	);
}
