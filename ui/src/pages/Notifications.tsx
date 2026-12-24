import {useState} from 'react';
import {api} from '../api';
import {Icon} from '../components/icons';
import {allOfType, conditionTexts, NotificationDialog, scopeTexts} from '../components/notificationDialog';
import {SortHeader, useSort} from '../components/sort';
import {Badge, Button, ConfirmDialog, Empty, ErrorBox, errorText, Menu, PageHeader, Spinner} from '../components/ui';
import {formatDate, formatRelative} from '../format';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import type {MailNotification} from '../types';
import {eventLabel} from '../webhookTemplate';

/**
 * The mail notifications of the signed in user, tokens can not manage them.
 */
export function Notifications() {
	const {principal, notify} = useSession();
	const signedInWithToken = principal?.tokenLevel != null;
	const notifications = useAsync(() => signedInWithToken ? Promise.resolve([]) : api.notifications(), [signedInWithToken]);
	const options = useAsync(() => signedInWithToken ? Promise.resolve(null) : api.notificationOptions(), [signedInWithToken]);
	const [creating, setCreating] = useState(false);
	const [editing, setEditing] = useState<MailNotification | null>(null);
	const [deleting, setDeleting] = useState<MailNotification | null>(null);
	const [testing, setTesting] = useState<string | null>(null);
	const canChoose = (options.data?.events.length ?? 0) > 0;
	const canSend = Boolean(options.data?.mailAvailable && options.data.email);
	
	const test = async (notification: MailNotification) => {
		setTesting(notification.id);
		try {
			await api.testNotification(notification.id);
			notify(`Test sent to ${options.data?.email}`);
		} catch (e) {
			notify(errorText(e), 'error');
		} finally {
			setTesting(null);
		}
	};
	
	const toggle = async (notification: MailNotification) => {
		try {
			await api.setNotificationActive(notification.id, !notification.active);
			notify(notification.active ? 'Notification disabled' : 'Notification enabled');
			notifications.reload();
		} catch (e) {
			notify(errorText(e), 'error');
		}
	};
	
	const {sorted, sort, toggle: toggleSort} = useSort<MailNotification, 'name' | 'scope' | 'events' | 'status' | 'created'>(notifications.data ?? [], {
		name: notification => notification.name.toLowerCase(),
		scope: notification => scopeTexts(notification).join(', '),
		events: notification => notification.events.length,
		status: notification => (notification.active ? 0 : 1),
		created: notification => notification.createdAt,
	});
	
	return (
		<>
			<PageHeader
				title="Notifications"
				subtitle="Get a mail when something happens in the repositories you can read. Events shortly after each other arrive in one mail."
				actions={canChoose && <Button variant="primary" onClick={() => setCreating(true)}><Icon name="plus" size={16}/>New notification</Button>}
			/>
			{options.data && !options.data.mailAvailable ? <div className="notice notice-warning small notification-notice">This server can not send mails, ask an administrator to configure smtp.</div>
				: options.data && !options.data.email && <div className="notice notice-warning small notification-notice">No mail is sent until you add an email address on your <a className="link" href={href('account')}>account page</a>.</div>}
			{(notifications.loading && !notifications.data || options.loading && !options.data && !signedInWithToken) && <Spinner/>}
			{(notifications.error ?? options.error) && <ErrorBox error={(notifications.error ?? options.error)!} onRetry={() => {
				notifications.reload();
				options.reload();
			}}/>}
			{signedInWithToken ? <Empty title="Password required">Sign in with your password to manage your notifications.</Empty>
				: notifications.data && options.data && (sorted.length === 0
					? <Empty title="No notifications">{canChoose ? 'Create a notification to get a mail about the events you choose.' : 'You can create notifications once you have access to a repository.'}</Empty>
					: (
						<div className="table-wrap">
							<table className="table">
								<thead>
								<tr>
									<SortHeader id="name" sort={sort} onSort={toggleSort}>Name</SortHeader>
									<SortHeader id="scope" sort={sort} onSort={toggleSort}>Repositories</SortHeader>
									<SortHeader id="events" sort={sort} onSort={toggleSort}>Events</SortHeader>
									<SortHeader id="status" sort={sort} onSort={toggleSort}>Status</SortHeader>
									<SortHeader id="created" sort={sort} onSort={toggleSort}>Created</SortHeader>
									<th/>
								</tr>
								</thead>
								<tbody>
								{sorted.map(notification => (
									<tr key={notification.id}>
										<td><strong className="notification-name">{notification.name}</strong>{notification.description && <small className="muted notification-description" title={notification.description}>{notification.description}</small>}</td>
										<td>{notification.repositories === null ? <span className="muted">All repositories</span>
											: scopeTexts(notification).length === 0 ? <span className="muted">None you can read</span>
												: <span title={[...(notification.repositoryTypes ?? []).map(allOfType), ...notification.repositories].join(', ')}>{scopeTexts(notification).join(', ')}</span>}</td>
										<td>
											{notification.events.length === 0 ? <span className="muted">None available to you</span> : (
												<span className="cell-inline">{notification.events.map(event => {
													const conditions = conditionTexts(event).join(' · ');
													return <Badge key={event.event} tone={conditions ? 'accent' : 'neutral'} title={conditions || 'Always'}>{eventLabel(event.event)}</Badge>;
												})}</span>
											)}
										</td>
										<td className="shrink">{notification.active ? <Badge tone="success">active</Badge> : <Badge tone="neutral">disabled</Badge>}</td>
										<td className="muted nowrap" title={formatDate(notification.createdAt)}>{formatRelative(notification.createdAt)}</td>
										<td className="actions">
											<span className="row-actions">
												<Button small variant="ghost" disabled={!canSend || testing === notification.id} onClick={() => test(notification)}>{testing === notification.id ? 'Sending…' : 'Send test'}</Button>
												<Menu label="Notification actions" items={[
													{label: 'Edit notification', icon: 'bell', onSelect: () => setEditing(notification)},
													{label: notification.active ? 'Disable' : 'Enable', icon: notification.active ? 'close' : 'check', onSelect: () => toggle(notification)},
													{label: 'Delete notification', icon: 'trash', onSelect: () => setDeleting(notification), danger: true},
												]}/>
											</span>
										</td>
									</tr>
								))}
								</tbody>
							</table>
						</div>
					))}
			
			{creating && options.data && <NotificationDialog options={options.data} onClose={() => setCreating(false)} onSaved={() => {
				setCreating(false);
				notifications.reload();
				notify('Notification created');
			}}/>}
			{editing && options.data && <NotificationDialog notification={editing} options={options.data} onClose={() => setEditing(null)} onSaved={() => {
				setEditing(null);
				notifications.reload();
				notify('Notification saved');
			}}/>}
			{deleting && (
				<ConfirmDialog
					title="Delete notification"
					confirmLabel="Delete"
					message={<>Delete the notification <strong>{deleting.name}</strong>?</>}
					onConfirm={async () => {
						await api.deleteNotification(deleting.id);
						notify('Notification deleted');
						notifications.reload();
					}}
					onClose={() => setDeleting(null)}
				/>
			)}
		</>
	);
}
