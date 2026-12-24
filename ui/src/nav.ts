import type {IconName} from './components/icons';
import {href} from './router';
import {canAdminister, type Principal} from './types';

export interface NavItem {
	/** The path of the page, its segments joined by slashes, empty for the overview. */
	id: string;
	label: string;
	icon: IconName;
	admin?: boolean;
	/** Only shown when signed in, hidden while browsing as a guest. */
	user?: boolean;
	/** Sub pages shown as a tree below the item, their ids start with the id of the item. */
	children?: NavItem[];
}

export function visibleTo(item: NavItem, principal: Principal | null): boolean {
	return (!item.admin || canAdminister(principal)) && (!item.user || principal !== null);
}

/** The items a principal sees, children included, an item that is hidden also hides its children. */
export function visibleItems(items: NavItem[], principal: Principal | null): NavItem[] {
	return items.filter(item => visibleTo(item, principal)).map(item => item.children ? {...item, children: visibleItems(item.children, principal)} : item);
}

/** Every item of a tree, parents before their children. */
export function flattenItems(items: NavItem[]): NavItem[] {
	return items.flatMap(item => [item, ...flattenItems(item.children ?? [])]);
}

export function navHref(item: NavItem): string {
	return href(...item.id.split('/').filter(Boolean));
}

/** Whether a path is the page of an item or one below it, e.g. a repository below repositories. */
export function contains(item: NavItem, path: string): boolean {
	return item.id === '' ? path === '' : path === item.id || path.startsWith(item.id + '/');
}

/** The id of the item a path belongs to, the deepest item of the tree that contains it, so a sub page is marked instead of its parent. */
export function activeId(items: NavItem[], path: string): string | undefined {
	return flattenItems(items).filter(item => contains(item, path)).sort((a, b) => b.id.length - a.id.length)[0]?.id;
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
			{
				id: 'storage', label: 'Storage', icon: 'storage', admin: true, children: [
					{id: 'storage/integrity', label: 'Integrity', icon: 'integrity', admin: true},
					{id: 'storage/settings', label: 'Storage settings', icon: 'settings', admin: true},
				],
			},
			{id: 'audit', label: 'Audit log', icon: 'audit', admin: true},
			{
				id: 'backup', label: 'Backup', icon: 'backup', admin: true, children: [
					{id: 'backup/manual', label: 'Manual', icon: 'download', admin: true},
					{id: 'backup/import', label: 'Import', icon: 'upload', admin: true},
					{id: 'backup/automatic', label: 'Automatic', icon: 'clock', admin: true},
				],
			},
			{
				id: 'settings', label: 'Settings', icon: 'settings', admin: true, children: [
					{id: 'settings/security', label: 'Security', icon: 'shield', admin: true},
					{id: 'settings/cleanup', label: 'Repository cleanup', icon: 'trash', admin: true},
				],
			},
		],
	},
	{
		label: 'Personal',
		items: [
			{id: 'tokens', label: 'Access tokens', icon: 'tokens', user: true},
			{id: 'notifications', label: 'Notifications', icon: 'bell', user: true},
			{id: 'account', label: 'Account', icon: 'account', user: true},
		],
	},
];
