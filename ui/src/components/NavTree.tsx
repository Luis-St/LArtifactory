import {type ReactNode, useEffect, useState} from 'react';
import {contains, type NavItem, navHref} from '../nav';
import {Icon} from './icons';

/**
 * One navigation item with its sub pages below it as a tree, nested items are rendered the same way so the tree can be as deep as the items are.
 * The sub pages open while the current page is inside the item, the chevron opens or closes them by hand until another branch is visited.
 */
export function NavTree({item, path, active, collapsed, depth = 0, extra}: {
	item: NavItem;
	/** The current path, its segments joined by slashes. */
	path: string;
	/** The id of the item marked as the current page. */
	active: string | undefined;
	collapsed: boolean;
	depth?: number;
	/** Content shown below the item that is not a sub page, e.g. the repository types below the artifacts. */
	extra?: ReactNode;
}) {
	const children = item.children ?? [];
	const inside = contains(item, path);
	// Null follows the route, a click on the chevron overrides it until the current page enters or leaves the branch
	const [expanded, setExpanded] = useState<boolean | null>(null);
	useEffect(() => setExpanded(null), [inside]);
	const open = children.length > 0 && (expanded ?? inside);
	const current = active === item.id;

	return (
		<div className="nav-tree">
			<div className="nav-tree-row">
				<a className={`nav-link${depth > 0 ? ' nav-sub-link' : ''}${current ? ' active' : inside && children.length > 0 ? ' nav-link-within' : ''}`} href={navHref(item)}
				   title={collapsed ? item.label : undefined} aria-current={current ? 'page' : undefined}>
					<Icon name={item.icon} size={depth > 0 ? 15 : undefined}/>
					<span className="nav-label">{item.label}</span>
				</a>
				{children.length > 0 && (
					<button type="button" className="nav-toggle" aria-expanded={open} aria-label={`${open ? 'Hide' : 'Show'} the pages of ${item.label}`} title={open ? 'Hide sub pages' : 'Show sub pages'}
							onClick={event => {
								// The sidebar closes on a click on mobile, opening a branch is no navigation
								event.stopPropagation();
								setExpanded(!open);
							}}>
						<Icon name="chevron-down" size={14}/>
					</button>
				)}
			</div>
			{open && (
				<div className="nav-sub" role="group" aria-label={item.label}>
					{children.map(child => <NavTree key={child.id} item={child} path={path} active={active} collapsed={collapsed} depth={depth + 1}/>)}
				</div>
			)}
			{extra}
		</div>
	);
}
