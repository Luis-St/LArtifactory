import {useState} from 'react';
import {api} from '../api';
import {Badge, Button, Card, Empty, ErrorBox, errorText, PageHeader, Spinner, TYPE_INFO, TypeBadge} from '../components/ui';
import {useAsync} from '../hooks';
import {repositoryHref} from '../router';
import {useSession} from '../session';
import {ACCESS_LEVELS, type Permission, sortRepositories, repositoryRef, repositoryName} from '../types';
import {levelTone} from './Users';
import {Select} from '../components/Select';
import {SortHeader, useSort} from '../components/sort';
import {Pagination, usePaging} from '../components/paging';
import {GrantForm, SubjectBadge} from '../components/grants';

/** The value of the subject filter, {@code user:name} or {@code group:name}. */
function subjectKey(permission: Permission): string {
	return permission.group ? `group:${permission.group}` : `user:${permission.username}`;
}

export function Permissions({params}: { params: URLSearchParams }) {
	const {notify} = useSession();
	const permissions = useAsync(() => api.permissions(), []);
	const users = useAsync(() => api.users(), []);
	const groups = useAsync(() => api.groups(), []);
	const repositories = useAsync(() => api.repositories(), []);
	const initialGroup = params.get('group');
	const initialUser = params.get('username');
	const [subjectFilter, setSubjectFilter] = useState(initialGroup ? `group:${initialGroup}` : initialUser ? `user:${initialUser}` : '');
	const [repositoryFilter, setRepositoryFilter] = useState('');

	const revoke = async (permission: Permission) => {
		try {
			await api.deletePermission(permission);
			notify(`Revoked ${permission.group ? `group ${permission.group}` : permission.username} on ${permission.repository}${permission.pattern ? ` (${permission.pattern})` : ''}`);
			permissions.reload();
		} catch (e) {
			notify(errorText(e), 'error');
		}
	};

	const typeOf = (name: string) => repositories.data?.find(entry => repositoryRef(entry) === name)?.type;
	const rows = (permissions.data ?? [])
		.filter(permission => (!subjectFilter || subjectKey(permission) === subjectFilter) && (!repositoryFilter || permission.repository === repositoryFilter));
	const {sorted, sort, toggle} = useSort<Permission, 'subject' | 'repository' | 'pattern' | 'level'>(rows, {
		subject: permission => subjectKey(permission),
		repository: permission => permission.repository,
		pattern: permission => permission.pattern ?? '',
		level: permission => ACCESS_LEVELS.indexOf(permission.level),
	});
	const {visible, paging} = usePaging(sorted);

	return (
		<>
			<PageHeader title="Permissions" subtitle="Grant users and groups access per repository or for all repositories with *, optionally restricted to a pattern. A user has the highest level of its own grants and those of its groups. Administrators always have full access."/>

			<Card title="Grant access">
				<GrantForm initialKind={initialGroup ? 'group' : 'user'} initialSubject={initialGroup ?? initialUser ?? ''} onGranted={permissions.reload}/>
			</Card>

			<div className="toolbar">
				<Select label="Filter user or group" value={subjectFilter} onChange={setSubjectFilter} options={[
					{value: '', label: 'All users and groups'},
					...(groups.data ?? []).map(group => ({value: `group:${group.name}`, label: group.name, hint: 'Group'})),
					...(users.data ?? []).map(user => ({value: `user:${user.username}`, label: user.username, hint: 'User'})),
				]}/>
				<Select label="Filter repository" value={repositoryFilter} onChange={setRepositoryFilter} options={[
					{value: '', label: 'All repositories'},
					{value: '*', label: 'Granted for all (*)'},
					...sortRepositories(repositories.data ?? []).map(entry => ({value: repositoryRef(entry), label: entry.name, hint: TYPE_INFO[entry.type].label})),
				]}/>
				{(subjectFilter || repositoryFilter) && <Button variant="ghost" onClick={() => {
					setSubjectFilter('');
					setRepositoryFilter('');
				}}>Clear filters</Button>}
				<div className="toolbar-spacer"/>
				<span className="muted small">{rows.length} {rows.length === 1 ? 'permission' : 'permissions'}</span>
			</div>

			{permissions.loading && !permissions.data && <Spinner/>}
			{permissions.error && <ErrorBox error={permissions.error} onRetry={permissions.reload}/>}
			{permissions.data && (rows.length === 0 ? <Empty title="No permissions">{subjectFilter || repositoryFilter ? 'No permissions match the filters.' : 'Grant a user or a group access to a repository above.'}</Empty> : (
				<div className="table-wrap">
					<table className="table">
						<thead>
						<tr>
							<SortHeader id="subject" sort={sort} onSort={toggle}>User or group</SortHeader>
							<SortHeader id="repository" sort={sort} onSort={toggle}>Repository</SortHeader>
							<SortHeader id="pattern" sort={sort} onSort={toggle}>Pattern</SortHeader>
							<SortHeader id="level" sort={sort} onSort={toggle}>Level</SortHeader>
							<th/>
						</tr>
						</thead>
						<tbody>
						{visible.map(permission => {
							const type = typeOf(permission.repository);
							return (
								<tr key={`${subjectKey(permission)}/${permission.repository}/${permission.pattern ?? ''}`}>
									<td><SubjectBadge permission={permission}/></td>
									<td>
										{permission.repository === '*' ? <span className="muted">* (all repositories)</span> : (
											<span className="cell-inline">
												{type && <TypeBadge type={type}/>}
												<a className="link" href={repositoryHref(permission.repository)}>{type ? repositoryName(permission.repository) : permission.repository}</a>
											</span>
										)}
									</td>
									<td>{permission.pattern ? <code>{permission.pattern}</code> : <span className="muted">Whole repository</span>}</td>
									<td><Badge tone={levelTone(permission.level)}>{permission.level}</Badge></td>
									<td className="actions"><Button small variant="ghost" className="danger-text" onClick={() => revoke(permission)}>Revoke</Button></td>
								</tr>
							);
						})}
						</tbody>
					</table>
					<Pagination paging={paging} noun="permissions"/>
				</div>
			))}
		</>
	);
}
