import {type FormEvent, useRef, useState} from 'react';
import {api} from '../api';
import {useAsync} from '../hooks';
import {sortRepositories, type Webhook, WEBHOOK_EVENTS} from '../types';
import {draftProblem, eventLabel, type PayloadDrafts, toDrafts, toPayloads} from '../webhookTemplate';
import {Icon} from './icons';
import {Select} from './Select';
import {Button, ConfirmDialog, ErrorBox, errorText, Field, Modal, Segmented, Spinner, TYPE_INFO} from './ui';
import {PayloadPage} from './webhookPayload';

const GENERAL = 'general';

/**
 * Creates a webhook, or edits one when it is given, with a page for its settings and one for the request body of every event it receives.
 * A stored secret is never shown, it is kept unless a new one is entered or it is removed.
 */
export function WebhookDialog({webhook, onClose, onSaved}: { webhook?: Webhook; onClose: () => void; onSaved: () => void }) {
	const repositories = useAsync(() => api.repositories(), []);
	const infos = useAsync(() => api.webhookEvents(), []);
	const [page, setPage] = useState<string>(GENERAL);
	const [url, setUrl] = useState(webhook?.url ?? '');
	const [repository, setRepository] = useState(webhook?.repository ?? '');
	const [secret, setSecret] = useState('');
	const [removeSecret, setRemoveSecret] = useState(false);
	const [all, setAll] = useState(webhook ? webhook.events.length === 0 : false);
	const [events, setEvents] = useState<string[]>(webhook?.events ?? []);
	const [drafts, setDrafts] = useState<PayloadDrafts>(() => toDrafts(webhook?.payloads ?? []));
	const [discarding, setDiscarding] = useState(false);
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();
	
	const received = WEBHOOK_EVENTS.filter(event => all || events.includes(event));
	const problemOf = (event: string) => draftProblem(drafts[event], infos.data?.find(info => info.event === event)?.values ?? []);
	const state = JSON.stringify([url, repository, secret, removeSecret, all, events, Object.entries(drafts).filter(([, draft]) => draft.custom)]);
	const initial = useRef(state);
	const toggleEvent = (event: string) => setEvents(current => current.includes(event) ? current.filter(entry => entry !== event) : [...current, event]);
	const close = () => state === initial.current ? onClose() : setDiscarding(true);
	
	const submit = async (event: FormEvent) => {
		event.preventDefault();
		// Enter submits a form, on the page of an event it would close the builder in the middle of the work
		if (page !== GENERAL && !(event.nativeEvent as SubmitEvent).submitter?.matches('[data-save]')) {
			return;
		}
		if (!url.trim() || received.length === 0) {
			setPage(GENERAL);
			setError(url.trim() ? 'Select at least one event' : 'The payload URL is missing');
			return;
		}
		const invalid = received.find(problemOf);
		if (invalid) {
			setPage(invalid);
			setError(`${eventLabel(invalid)}: ${problemOf(invalid)}`);
			return;
		}
		setBusy(true);
		setError(undefined);
		// Only what the dialog shows is saved, the body of an event that is not received is dropped
		const payloads = toPayloads(received, drafts);
		const selected = all ? [] : events;
		try {
			if (webhook) {
				await api.updateWebhook(webhook.id, {url: url.trim(), repository, events: selected, secret: removeSecret ? '' : secret.trim() || undefined, payloads});
			} else {
				await api.createWebhook({url: url.trim(), repository: repository || undefined, secret: secret.trim() || undefined, events: selected, active: true, payloads});
			}
			onSaved();
		} catch (e) {
			setError(errorText(e));
			setBusy(false);
		}
	};
	
	const info = infos.data?.find(entry => entry.event === page);
	return (
		<Modal title={webhook ? 'Edit webhook' : 'New webhook'} onClose={close} size="full">
			<form className="webhook-form" onSubmit={submit} noValidate>
				<nav className="webhook-nav" aria-label="Webhook pages">
					<button type="button" className={page === GENERAL ? 'webhook-nav-active' : ''} aria-current={page === GENERAL ? 'page' : undefined} onClick={() => setPage(GENERAL)}><Icon name="settings" size={16}/><span>General</span></button>
					<span className="webhook-nav-title">Payloads</span>
					{received.map(event => (
						<button key={event} type="button" className={page === event ? 'webhook-nav-active' : ''} aria-current={page === event ? 'page' : undefined} onClick={() => setPage(event)}>
							<span>{eventLabel(event)}</span>
							{problemOf(event) ? <small className="webhook-nav-problem">invalid</small> : drafts[event]?.custom && <small>custom</small>}
						</button>
					))}
					{received.length === 0 && <small className="muted webhook-nav-empty">Every event you select gets a page here</small>}
				</nav>
				<div className="webhook-page">
					{page === GENERAL ? (
						<div className="webhook-general">
							<Field label="Payload URL" hint="An http(s) endpoint that receives a POST for each event">
								<input value={url} onChange={e => setUrl(e.target.value)} autoFocus placeholder="https://ci.example.com/hooks/lartifactory" maxLength={1024}/>
							</Field>
							<Field label="Repository" hint="Leave empty to receive events from all repositories">
								<Select label="Repository" value={repository} onChange={setRepository} options={[
									{value: '', label: 'All repositories'},
									...sortRepositories(repositories.data ?? []).map(repo => ({value: repo.name, label: repo.name, hint: TYPE_INFO[repo.type].label})),
								]}/>
							</Field>
							<Field label="Secret" hint={webhook?.hasSecret ? 'A secret is set, enter a new one to replace it' : 'Optional, used to sign payloads with HMAC-SHA256 (X-LArtifactory-Signature)'}>
								<input value={secret} onChange={e => setSecret(e.target.value)} placeholder={webhook?.hasSecret ? 'Keep the current secret' : 'Unsigned'} maxLength={256} disabled={removeSecret}/>
							</Field>
							{webhook?.hasSecret && (
								<label className="checkbox-inline">
									<input type="checkbox" checked={removeSecret} onChange={e => setRemoveSecret(e.target.checked)}/>
									<span>Remove the secret, payloads are sent unsigned</span>
								</label>
							)}
							<Field group label="Events" hint={all ? 'Events added in later versions are received too' : 'Each selected event gets its own page to customize the payload'}>
								<div><Segmented label="Received events" value={all ? 'all' : 'selected'} onChange={value => setAll(value === 'all')} options={[{id: 'selected', label: 'Selected events'}, {id: 'all', label: 'All events'}]}/></div>
								{!all && (
									<div className="checkbox-list">
										{WEBHOOK_EVENTS.map(event => (
											<label key={event}>
												<input type="checkbox" checked={events.includes(event)} onChange={() => toggleEvent(event)}/>
												<span className="event-option"><span>{eventLabel(event)}</span><code className="faint">{event}</code></span>
											</label>
										))}
									</div>
								)}
							</Field>
						</div>
					) : infos.error ? <ErrorBox error={infos.error} onRetry={infos.reload}/> : !info ? <Spinner/> : (
						<PayloadPage key={page} info={info} draft={drafts[page]} drafts={drafts} onChange={draft => {
							setError(undefined);
							setDrafts(current => ({...current, [page]: draft}));
						}}/>
					)}
				</div>
				<div className="webhook-footer">
					{error && <ErrorBox error={error}/>}
					<Button onClick={close} disabled={busy} type="button">Cancel</Button>
					<Button variant="primary" type="submit" data-save="" disabled={busy}>{busy ? 'Saving…' : webhook ? 'Save webhook' : 'Create webhook'}</Button>
				</div>
			</form>
			{discarding && <ConfirmDialog title="Discard changes" confirmLabel="Discard" message="The changes of this webhook were not saved." onConfirm={async () => onClose()} onClose={() => setDiscarding(false)}/>}
		</Modal>
	);
}
