import type {IconName} from './components/icons';
import {canAdminister, type Principal} from './types';

export interface NavItem {
	id: string;
	label: string;
	icon: IconName;
	admin?: boolean;
	/** Only shown when signed in, hidden while browsing as a guest. */
	user?: boolean;
}

export function visibleTo(item: NavItem, principal: Principal | null): boolean {
	return (!item.admin || canAdminister(principal)) && (!item.user || principal !== null);
}

export const NAV_GROUPS: { label?: string; items: NavItem[] }[] = [
	{
		items: [
			{id: '', label: 'Overview', icon: 'overview'},
			{id: 'artifacts', label: 'Artifacts', icon: 'artifacts'},
			{id: 'repositories', label: 'Repositories', icon: 'repositories'},
			{id: 'vulnerabilities', label: 'Vulnerabilities', icon: 'shield'},
		],
	},
	{
		label: 'Administration',
		items: [
			{id: 'users', label: 'Users', icon: 'users', admin: true},
			{id: 'groups', label: 'Groups', icon: 'groups', admin: true},
			{id: 'permissions', label: 'Permissions', icon: 'permissions', admin: true},
			{id: 'webhooks', label: 'Webhooks', icon: 'webhooks', admin: true},
			{id: 'storage', label: 'Storage', icon: 'storage', admin: true},
			{id: 'audit', label: 'Audit log', icon: 'audit', admin: true},
			{id: 'integrity', label: 'Storage integrity', icon: 'integrity', admin: true},
			{id: 'backup', label: 'Backup', icon: 'backup', admin: true},
			{id: 'settings', label: 'Settings', icon: 'settings', admin: true},
		],
	},
	{
		label: 'Personal',
		items: [
			{id: 'tokens', label: 'Access tokens', icon: 'tokens', user: true},
			{id: 'account', label: 'Account', icon: 'account', user: true},
		],
	},
];
