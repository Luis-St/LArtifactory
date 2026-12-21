import {type FormEvent, type ReactNode, useRef, useState} from 'react';
import {api} from '../api';
import {useAsync} from '../hooks';
import {sortRepositories, type Webhook, WEBHOOK_EVENTS} from '../types';
import {draftProblem, eventDescription, eventLabel, type PayloadDrafts, preview, standardTemplate, toDrafts, toJson, toPayloads} from '../webhookTemplate';
import {Icon} from './icons';
import {Select} from './Select';
import {Badge, Button, CodeBlock, ConfirmDialog, ErrorBox, errorText, Field, Modal, Segmented, Spinner, TYPE_INFO} from './ui';
import {PayloadPage} from './webhookPayload';

const TARGET = 'target';
const EVENTS = 'events';
const REVIEW = 'review';

/**
 * Builds a webhook step by step, or edits one when it is given: its target, its events, the request body of every event and a review.
 * A stored secret is never shown, it is kept unless a new one is entered or it is removed.
 */
export function WebhookDialog({webhook, onClose, onSaved}: { webhook?: Webhook; onClose: () => void; onSaved: () => void }) {
	const repositories = useAsync(() => api.repositories(), []);
	const infos = useAsync(() => api.webhookEvents(), []);
	const [step, setStep] = useState<string>(TARGET);
	const [visited, setVisited] = useState<string[]>([TARGET]);
	const [url, setUrl] = useState(webhook?.url ?? '');
	const [repository, setRepository] = useState(webhook?.repository ?? '');
	const [secret, setSecret] = useState('');
	const [removeSecret, setRemoveSecret] = useState(false);
	const [all, setAll] = useState(webhook ? webhook.events.length === 0 : false);
	const [events, setEvents] = useState<string[]>(webhook?.events ?? []);
	const [shown, setShown] = useState<string>(webhook?.events[0] ?? WEBHOOK_EVENTS[0]);
	const [drafts, setDrafts] = useState<PayloadDrafts>(() => toDrafts(webhook?.payloads ?? []));
	const [discarding, setDiscarding] = useState(false);
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();
	
	const received = WEBHOOK_EVENTS.filter(event => all || events.includes(event));
	const steps: string[] = [TARGET, EVENTS, ...received, REVIEW];
	const position = steps.indexOf(step);
	const signed = webhook?.hasSecret ? !removeSecret : secret.trim() !== '';
	const infoOf = (event: string) => infos.data?.find(info => info.event === event);
	const problemOf = (entry: string): string | undefined => {
		if (entry === TARGET) {
			return !url.trim() ? 'Enter the payload URL' : /^https?:\/\/\S+$/i.test(url.trim()) ? undefined : 'The payload URL must start with http:// or https://';
		}
		if (entry === EVENTS) {
			return received.length === 0 ? 'Select at least one event' : undefined;
		}
		return entry === REVIEW ? undefined : draftProblem(drafts[entry], infoOf(entry)?.values ?? []);
	};
	const state = JSON.stringify([url, repository, secret, removeSecret, all, events, Object.entries(drafts).filter(([, draft]) => draft.custom)]);
	const initial = useRef(state);
	const close = () => state === initial.current ? onClose() : setDiscarding(true);
	
	const go = (target: string) => {
		setError(undefined);
		setStep(target);
		setVisited(current => current.includes(target) ? current : [...current, target]);
	};
	const next = () => {
		const problem = problemOf(step);
		if (problem) {
			setError(problem);
		} else if (position < steps.length - 1) {
			go(steps[position + 1]);
		}
	};
	const toggleEvent = (event: string) => {
		setError(undefined);
		setShown(event);
		setEvents(current => current.includes(event) ? current.filter(entry => entry !== event) : [...current, event]);
	};
	
	const save = async () => {
		const invalid = steps.find(problemOf);
		if (invalid) {
			go(invalid);
			setError(problemOf(invalid));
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
	
	const body = (event: string) => {
		const info = infoOf(event);
		return info ? preview(drafts[event]?.custom ? toJson(drafts[event].root) : standardTemplate(info.values), info.values) : '';
	};
	const request = (event: string) => [
		`POST ${url.trim() || 'https://…'}`,
		'Content-Type: application/json',
		`X-LArtifactory-Event: ${event}`,
		'X-LArtifactory-Delivery: 5f0c…',
		...(signed ? ['X-LArtifactory-Signature: sha256=…'] : []),
	].join('\n');
	const stepButton = (entry: string, label: string, hint: string) => {
		const problem = problemOf(entry);
		const seen = visited.includes(entry) || webhook !== undefined;
		const current = entry === step;
		return (
			<button key={entry} type="button" className={`builder-step${current ? ' builder-step-active' : ''}${seen && problem && !current ? ' builder-step-invalid' : ''}`} aria-current={current ? 'step' : undefined}
					disabled={!seen} onClick={() => go(entry)}>
				<span className="builder-step-number">{seen && !current && entry !== REVIEW ? (problem ? '!' : <Icon name="check" size={13}/>) : steps.indexOf(entry) + 1}</span>
				<span className="builder-step-text"><span>{label}</span><small>{seen && problem && !current ? 'Needs attention' : hint}</small></span>
			</button>
		);
	};
	
	let page: ReactNode;
	if (step === TARGET) {
		page = (
			<BuilderPage title="Target" description="Where the requests are sent to and which repository they are about" side={
				<>
					<CodeBlock title="Request" code={request(received[0] ?? WEBHOOK_EVENTS[0])}/>
					<p className="muted small builder-note">Every event is sent as a JSON POST. A delivery that fails is retried twice, all attempts carry the same delivery id.</p>
				</>
			}>
				<Field label="Payload URL" hint="An http(s) endpoint that receives a POST for each event">
					<input value={url} onChange={e => {
						setError(undefined);
						setUrl(e.target.value);
					}} autoFocus placeholder="https://ci.example.com/hooks/lartifactory" maxLength={1024}/>
				</Field>
				<Field label="Repository" hint={repository ? 'Only events of this repository are sent' : 'Events of every repository are sent'}>
					<Select label="Repository" value={repository} onChange={setRepository} options={[
						{value: '', label: 'All repositories'},
						...sortRepositories(repositories.data ?? []).map(repo => ({value: repo.name, label: repo.name, hint: TYPE_INFO[repo.type].label})),
					]}/>
				</Field>
				<Field label="Secret" hint={webhook?.hasSecret ? 'A secret is set, enter a new one to replace it' : 'Optional, signs every request with HMAC-SHA256 so the receiver can verify it'}>
					<input value={secret} onChange={e => setSecret(e.target.value)} placeholder={webhook?.hasSecret ? 'Keep the current secret' : 'Unsigned'} maxLength={256} disabled={removeSecret}/>
				</Field>
				{webhook?.hasSecret && (
					<label className="checkbox-inline">
						<input type="checkbox" checked={removeSecret} onChange={e => setRemoveSecret(e.target.checked)}/>
						<span>Remove the secret, requests are sent unsigned</span>
					</label>
				)}
			</BuilderPage>
		);
	} else if (step === EVENTS) {
		page = (
			<BuilderPage title="Events" description="Every event you select gets its own step to build its request body" actions={
				<Segmented label="Received events" value={all ? 'all' : 'selected'} onChange={value => {
					setError(undefined);
					setAll(value === 'all');
				}} options={[{id: 'selected', label: 'Selected events'}, {id: 'all', label: 'All events'}]}/>
			} side={<CodeBlock title={`Body of ${eventLabel(shown)}`} code={body(shown)}/>}>
				<div className="builder-cards">
					{WEBHOOK_EVENTS.map(event => (
						<label key={event} className={`builder-card${received.includes(event) ? ' builder-card-active' : ''}`} onMouseEnter={() => setShown(event)}>
							<input type="checkbox" checked={received.includes(event)} disabled={all} onChange={() => toggleEvent(event)} onFocus={() => setShown(event)}/>
							<span><strong>{eventLabel(event)}</strong><small className="muted">{eventDescription(event)}</small></span>
						</label>
					))}
				</div>
				<small className="muted">{all ? 'Events that are added in later versions are received too.' : `${received.length} of ${WEBHOOK_EVENTS.length} events selected`}</small>
			</BuilderPage>
		);
	} else if (step === REVIEW) {
		const event = received.includes(shown as typeof received[number]) ? shown : received[0];
		page = (
			<BuilderPage title="Review" description="Check the webhook before it is saved" side={event && (
				<>
					<CodeBlock title="Request" code={request(event)}/>
					<CodeBlock title={`Body of ${eventLabel(event)}`} code={body(event)}/>
				</>
			)}>
				<section className="builder-review">
					<div className="builder-review-header"><h4>Target</h4><Button small variant="ghost" type="button" onClick={() => go(TARGET)}>Edit</Button></div>
					<dl className="details">
						<dt>Payload URL</dt><dd className="break">{url.trim()}</dd>
						<dt>Repository</dt><dd>{repository || 'All repositories'}</dd>
						<dt>Signature</dt><dd>{signed ? 'HMAC-SHA256' : 'Unsigned'}</dd>
					</dl>
				</section>
				<section className="builder-review">
					<div className="builder-review-header"><h4>{all ? 'All events' : received.length === 1 ? '1 event' : `${received.length} events`}</h4><Button small variant="ghost" type="button" onClick={() => go(EVENTS)}>Edit</Button></div>
					<div className="builder-review-events">
						{received.map(entry => (
							<div key={entry} className={entry === event ? 'builder-review-active' : ''}>
								<button type="button" onClick={() => setShown(entry)}>{eventLabel(entry)}</button>
								{problemOf(entry) ? <Badge tone="danger">invalid</Badge> : drafts[entry]?.custom ? <Badge tone="accent">custom body</Badge> : <Badge>standard body</Badge>}
								<Button small variant="ghost" type="button" onClick={() => go(entry)}>Edit</Button>
							</div>
						))}
					</div>
				</section>
			</BuilderPage>
		);
	} else {
		const info = infoOf(step);
		page = infos.error ? <ErrorBox error={infos.error} onRetry={infos.reload}/> : !info ? <Spinner/> : (
			<PayloadPage info={info} draft={drafts[step]} drafts={drafts} onChange={draft => {
				setError(undefined);
				setDrafts(current => ({...current, [step]: draft}));
			}}/>
		);
	}
	
	return (
		<Modal title={webhook ? 'Edit webhook' : 'New webhook'} onClose={close} size="full">
			<form className="builder" noValidate onSubmit={(event: FormEvent) => {
				event.preventDefault();
				next();
			}}>
				<nav className="builder-steps" aria-label="Steps">
					{stepButton(TARGET, 'Target', signed ? 'Signed' : 'Unsigned')}
					{stepButton(EVENTS, 'Events', all ? 'All events' : `${received.length} selected`)}
					{received.map(event => stepButton(event, eventLabel(event), drafts[event]?.custom ? 'Custom body' : 'Standard body'))}
					{stepButton(REVIEW, 'Review', webhook ? 'Check and save' : 'Check and create')}
				</nav>
				<div className="builder-page" key={step}>{page}</div>
				<div className="builder-footer">
					<Button onClick={close} disabled={busy} type="button">Cancel</Button>
					<span className="builder-status" role="status">{error ? <span className="builder-error" title={error}>{error}</span> : <span className="muted">Step {position + 1} of {steps.length}</span>}</span>
					<Button type="button" onClick={() => go(steps[position - 1])} disabled={busy || position === 0}><Icon name="chevron-left" size={15}/>Back</Button>
					{webhook && step !== REVIEW && <Button type="button" onClick={save} disabled={busy}>{busy ? 'Saving…' : 'Save'}</Button>}
					{/* Enter goes on from the first steps, in the builder of a body it would leave it in the middle of the work */}
					{step === REVIEW
						? <Button key="save" variant="primary" type="button" className="builder-primary" onClick={save} disabled={busy}>{busy ? 'Saving…' : webhook ? 'Save webhook' : 'Create webhook'}</Button>
						: step === TARGET || step === EVENTS
							? <Button key="submit" variant="primary" type="submit" className="builder-primary">Next</Button>
							: <Button key="next" variant="primary" type="button" className="builder-primary" onClick={next}>Next</Button>}
				</div>
			</form>
			{discarding && <ConfirmDialog title="Discard changes" confirmLabel="Discard" message="The changes of this webhook were not saved." onConfirm={async () => onClose()} onClose={() => setDiscarding(false)}/>}
		</Modal>
	);
}

/**
 * The layout every step has: a header, the content and a panel that shows what is sent.
 */
function BuilderPage({title, description, actions, side, children}: { title: string; description: string; actions?: ReactNode; side: ReactNode; children: ReactNode }) {
	return (
		<div className="payload-page">
			<div className="payload-toolbar">
				<div><h3>{title}</h3><small className="muted">{description}</small></div>
				{actions}
			</div>
			<div className="payload-columns">
				<div className="payload-editor builder-content">{children}</div>
				<div className="payload-side">{side}</div>
			</div>
		</div>
	);
}
