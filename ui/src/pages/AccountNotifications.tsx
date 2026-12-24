import {type FormEvent, useEffect, useState} from 'react';
import {api} from '../api';
import {Button, Card, Empty, ErrorBox, errorText, Field, Segmented, Spinner, Toggle} from '../components/ui';
import {useAsync} from '../hooks';
import {useSession} from '../session';
import type {NotificationSettings} from '../types';
import {eventDescription, eventLabel} from '../webhookTemplate';

/** The comparable choice of a user, the order in which events and repositories were ticked does not matter. */
function choiceKey({events, repositories, ownChanges}: Pick<NotificationSettings, 'events' | 'repositories' | 'ownChanges'>): string {
	return JSON.stringify([[...events].sort(), repositories && [...repositories].sort(), ownChanges]);
}

/**
 * The events the user gets a mail about, only those its permissions allow can be chosen.
 *
 * @param version Changes when the email address may have changed, the settings are then loaded again
 */
export function NotificationsCard({signedInWithToken, version}: { signedInWithToken: boolean; version: number }) {
	const settings = useAsync(() => (signedInWithToken ? Promise.resolve(null) : api.notificationSettings()), [signedInWithToken, version]);
	const data = settings.data;
	return (
		<Card title="Mail notifications">
			{signedInWithToken ? <Empty title="Password required">Sign in with your password to choose your notifications.</Empty>
				: settings.error ? <ErrorBox error={settings.error} onRetry={settings.reload}/>
					: !data ? <Spinner rows={3}/>
						: data.availableEvents.length === 0 ? <Empty title="No events available">You can choose events once you have access to a repository.</Empty>
							: <NotificationsForm settings={data}/>}
		</Card>
	);
}

function NotificationsForm({settings}: { settings: NotificationSettings }) {
	const {notify} = useSession();
	const repositories = useAsync(() => api.repositories(), []);
	const [saved, setSaved] = useState(settings);
	const [events, setEvents] = useState(settings.events);
	const [selected, setSelected] = useState<string[] | null>(settings.repositories);
	const [ownChanges, setOwnChanges] = useState(settings.ownChanges);
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();
	// A reload after a change of the email address keeps the choices that are not saved yet
	useEffect(() => setSaved(settings), [settings]);
	
	const choice = {events, repositories: selected, ownChanges};
	const dirty = choiceKey(choice) !== choiceKey(saved);
	const incomplete = events.length > 0 && selected?.length === 0;
	const toggleEvent = (event: string) => setEvents(current => current.includes(event) ? current.filter(entry => entry !== event) : [...current, event]);
	const toggleRepository = (name: string) => setSelected(current => current?.includes(name) ? current.filter(entry => entry !== name) : [...current ?? [], name]);
	
	const save = async (event: FormEvent) => {
		event.preventDefault();
		setBusy(true);
		setError(undefined);
		try {
			setSaved(await api.updateNotificationSettings(choice));
			notify('Notifications saved');
		} catch (e) {
			setError(errorText(e));
		}
		setBusy(false);
	};
	
	return (
		<form className="form" onSubmit={save}>
			<p className="muted small">
				{!settings.mailAvailable ? 'This server can not send mails, ask an administrator to configure smtp.'
					: settings.email ? `Mails are sent to ${settings.email}. Events that happen shortly after each other arrive in one mail.`
						: 'Add an email address under Security first, no mail is sent without one.'}
			</p>
			{settings.availableEvents.map(event => (
				<Toggle key={event} checked={events.includes(event)} onChange={() => toggleEvent(event)} label={eventLabel(event)} description={eventDescription(event)}/>
			))}
			<Field group label="Repositories" hint={selected === null ? 'Includes repositories you get access to later' : undefined}>
				<Segmented<'all' | 'selected'>
					label="Repositories"
					value={selected === null ? 'all' : 'selected'}
					onChange={scope => setSelected(scope === 'all' ? null : saved.repositories ?? [])}
					options={[
						{id: 'all', label: 'All I can read'},
						{id: 'selected', label: 'Selected'},
					]}
				/>
				{selected !== null && (repositories.error ? <ErrorBox error={repositories.error} onRetry={repositories.reload}/>
					: !repositories.data ? <Spinner rows={2}/> : (
						<div className="checkbox-list notification-repositories">
							{repositories.data.map(repository => (
								<label key={repository.name}>
									<input type="checkbox" checked={selected.includes(repository.name)} onChange={() => toggleRepository(repository.name)}/>
									<span>{repository.name}</span>
								</label>
							))}
						</div>
					))}
			</Field>
			<Toggle checked={ownChanges} onChange={setOwnChanges} label="Include my own changes" description="Also send a mail about what you published, deleted or changed yourself"/>
			{error && <ErrorBox error={error}/>}
			<div className="cell-inline">
				<Button variant="primary" type="submit" disabled={busy || !dirty || incomplete}>{busy ? 'Saving…' : 'Save changes'}</Button>
				{incomplete && <span className="muted small">Select at least one repository.</span>}
			</div>
		</form>
	);
}
