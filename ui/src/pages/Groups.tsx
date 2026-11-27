import {type FormEvent, useState} from 'react';
import {api} from '../api';
import {Icon} from '../components/icons';
import {Avatar, Badge, Button, ConfirmDialog, Empty, ErrorBox, errorText, Field, Menu, Modal, PageHeader, SearchField, Spinner} from '../components/ui';
import {formatDate} from '../format';
import {useAsync} from '../hooks';
import {href, navigate} from '../router';
import {useSession} from '../session';
import type {Group} from '../types';
import {levelTone} from './Users';
import {Select} from '../components/Select';
import {SortHeader, useSort} from '../components/sort';
import {grantLabel} from '../components/grants';

/**
 * Groups of users, the permissions of a group apply to all of its members. A group never grants administration, that stays a flag of the user.
 */
export function Groups() {
	const {notify} = useSession();
	const groups = useAsync(() => api.groups(), []);
	const permissions = useAsync(() => api.permissions(), []);
	const [search, setSearch] = useState('');
	const [creating, setCreating] = useState(false);
	const [editing, setEditing] = useState<Group | null>(null);
	const [members, setMembers] = useState<Group | null>(null);
	const [deleting, setDeleting] = useState<Group | null>(null);

	const query = search.trim().toLowerCase();
	const rows = (groups.data ?? []).filter(group => !query || group.name.toLowerCase().includes(query) || group.members.some(member => member.toLowerCase().includes(query)));
	const grantsOf = (group: string) => (permissions.data ?? []).filter(permission => permission.group === group);
	const {sorted, sort, toggle} = useSort<Group, 'group' | 'members' | 'permissions' | 'created'>(rows, {
		group: group => group.name,
		members: group => group.members.length,
		permissions: group => grantsOf(group.name).length,
		created: group => group.createdAt,
	});
	const reload = () => {
		groups.reload();
		permissions.reload();
	};

	return (
		<>
			<PageHeader title="Groups" subtitle="Permissions granted to a group apply to all of its members. Administration is never granted by a group, it stays a flag of the user."
						actions={<Button variant="primary" onClick={() => setCreating(true)}><Icon name="plus" size={16}/>New group</Button>}/>
			{groups.data && groups.data.length > 5 && (
				<div className="toolbar">
					<SearchField placeholder="Search groups or members…" value={search} onChange={setSearch}/>
				</div>
			)}
			{groups.loading && !groups.data && <Spinner/>}
			{groups.error && <ErrorBox error={groups.error} onRetry={groups.reload}/>}
			{groups.data && (rows.length === 0 ? <Empty title={groups.data.length === 0 ? 'No groups' : 'No matching groups'}>{groups.data.length === 0 ? 'Create a group to grant several users the same access.' : undefined}</Empty> : (
				<div className="table-wrap">
					<table className="table">
						<thead>
						<tr>
							<SortHeader id="group" sort={sort} onSort={toggle}>Group</SortHeader>
							<SortHeader id="members" sort={sort} onSort={toggle}>Members</SortHeader>
							<SortHeader id="permissions" sort={sort} onSort={toggle}>Permissions</SortHeader>
							<SortHeader id="created" sort={sort} onSort={toggle}>Created</SortHeader>
							<th/>
						</tr>
						</thead>
						<tbody>
						{sorted.map(group => {
							const granted = grantsOf(group.name);
							return (
								<tr key={group.name}>
									<td>
										<strong>{group.name}</strong>
										{group.description && <div className="muted small">{group.description}</div>}
									</td>
									<td>
										{group.members.length === 0 ? <span className="faint">No members</span> : (
											<span className="permission-badges">
												{group.members.map(member => <Badge key={member}>{member}</Badge>)}
											</span>
										)}
									</td>
									<td>
										{granted.length === 0 ? <span className="faint">No access</span> : (
											<span className="permission-badges">
												{granted.map(permission => (
													<a key={`${permission.repository}/${permission.pattern ?? ''}`} href={`${href('permissions')}?group=${encodeURIComponent(group.name)}`} title="Manage permissions">
														<Badge tone={levelTone(permission.level)}>{grantLabel(permission)}</Badge>
													</a>
												))}
											</span>
										)}
									</td>
									<td className="muted nowrap">{formatDate(group.createdAt)}</td>
									<td className="actions">
										<Menu label={`Actions for ${group.name}`} items={[
											{label: 'Manage members', icon: 'users', onSelect: () => setMembers(group)},
											{label: 'Manage permissions', icon: 'permissions', onSelect: () => navigate(`${href('permissions')}?group=${encodeURIComponent(group.name)}`)},
											{label: 'Rename or describe', icon: 'groups', onSelect: () => setEditing(group)},
											{label: 'Delete group', icon: 'trash', onSelect: () => setDeleting(group), danger: true},
										]}/>
									</td>
								</tr>
							);
						})}
						</tbody>
					</table>
				</div>
			))}

			{creating && <GroupDialog onClose={() => setCreating(false)} onSaved={() => {
				setCreating(false);
				reload();
			}}/>}
			{editing && <GroupDialog group={editing} onClose={() => setEditing(null)} onSaved={() => {
				setEditing(null);
				reload();
			}}/>}
			{members && <MembersDialog group={members} onClose={() => {
				setMembers(null);
				reload();
			}}/>}
			{deleting && (
				<ConfirmDialog
					title="Delete group"
					message={<>Delete <strong>{deleting.name}</strong> with its permissions? Its {deleting.members.length === 1 ? 'member keeps' : 'members keep'} only their own permissions.</>}
					onConfirm={async () => {
						await api.deleteGroup(deleting.name);
						notify(`Group ${deleting.name} deleted`);
						reload();
					}}
					onClose={() => setDeleting(null)}
				/>
			)}
		</>
	);
}

/**
 * Creates a group, or renames a given group and changes its description. A rename keeps the members and the permissions.
 */
function GroupDialog({group, onClose, onSaved}: { group?: Group; onClose: () => void; onSaved: () => void }) {
	const {notify} = useSession();
	const [name, setName] = useState(group?.name ?? '');
	const [description, setDescription] = useState(group?.description ?? '');
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();

	const submit = async (event: FormEvent) => {
		event.preventDefault();
		setBusy(true);
		setError(undefined);
		try {
			if (group) {
				await api.updateGroup(group.name, {name: name.trim(), description: description.trim()});
				notify(name.trim() === group.name ? `Group ${group.name} saved` : `Group ${group.name} renamed to ${name.trim()}`);
			} else {
				await api.createGroup({name: name.trim(), description: description.trim() || undefined});
				notify(`Group ${name.trim()} created`);
			}
			onSaved();
		} catch (e) {
			setError(errorText(e));
			setBusy(false);
		}
	};

	return (
		<Modal title={group ? `Edit ${group.name}` : 'New group'} onClose={onClose}>
			<form className="form" onSubmit={submit}>
				<Field label="Name" hint={group ? 'The members and permissions move with the new name' : 'Letters, digits and . _ @ -, compared without case'}>
					<input value={name} onChange={event => setName(event.target.value)} required autoFocus autoComplete="off" maxLength={128}/>
				</Field>
				<Field label="Description" hint="Optional, what the group is for">
					<input value={description} onChange={event => setDescription(event.target.value)} maxLength={1024}/>
				</Field>
				{error && <ErrorBox error={error}/>}
				<div className="modal-footer">
					<Button onClick={onClose} disabled={busy}>Cancel</Button>
					<Button variant="primary" type="submit" disabled={busy || !name.trim()}>{busy ? 'Saving…' : group ? 'Save group' : 'Create group'}</Button>
				</div>
			</form>
		</Modal>
	);
}

/**
 * Adds and removes the members of a group, each change is saved right away.
 */
function MembersDialog({group, onClose}: { group: Group; onClose: () => void }) {
	const {notify} = useSession();
	const users = useAsync(() => api.users(), []);
	const [members, setMembers] = useState(group.members);
	const [username, setUsername] = useState('');
	const [busy, setBusy] = useState(false);

	const change = async (action: () => Promise<Group>, message: string) => {
		setBusy(true);
		try {
			setMembers((await action()).members);
			setUsername('');
			notify(message);
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setBusy(false);
		}
	};
	const candidates = (users.data ?? []).filter(user => !members.includes(user.username));

	return (
		<Modal title={`Members of ${group.name}`} onClose={onClose} footer={<Button variant="primary" onClick={onClose}>Done</Button>}>
			<div className="form">
				<div className="inline-form">
					<Select label="User" placeholder="Select user…" value={username} onChange={setUsername}
							options={candidates.map(user => ({value: user.username, label: user.username, hint: user.admin ? 'Administrator' : undefined}))}/>
					<Button variant="primary" disabled={busy || !username} onClick={() => change(() => api.addGroupMember(group.name, username), `${username} added to ${group.name}`)}>Add</Button>
				</div>
				{members.length === 0 ? <Empty title="No members">Add users to give them the permissions of the group.</Empty> : (
					<ul className="member-list">
						{members.map(member => (
							<li key={member}>
								<span className="cell-inline"><Avatar name={member} size="small"/>{member}</span>
								<Button small variant="ghost" className="danger-text" disabled={busy}
										onClick={() => change(() => api.removeGroupMember(group.name, member), `${member} removed from ${group.name}`)}>Remove</Button>
							</li>
						))}
					</ul>
				)}
			</div>
		</Modal>
	);
}
