import {type FormEvent, type ReactNode, useRef, useState} from 'react';
import {api} from '../api';
import {useAsync} from '../hooks';
import {type MailNotification, type NotificationEvent, type NotificationOptions, PATTERN_HINTS, type Repository, REPOSITORY_TYPES, type RepositoryType, SEVERITIES, sortRepositories, repositoryRef} from '../types';
import {eventDescription, eventLabel} from '../webhookTemplate';
import {Icon} from './icons';
import {Select} from './Select';
import {Badge, Button, ConfirmDialog, Empty, ErrorBox, errorText, Field, Modal, SearchField, Spinner, Toggle, TYPE_INFO, TypeBadge, TypeIcon} from './ui';
import {BuilderPage} from './webhookDialog';
import {Choice} from './webhookPayload';

const GENERAL = 'general';
const REPOSITORIES = 'repositories';
const EVENTS = 'events';
const REVIEW = 'review';

const KINDS: Record<string, string> = {missing: 'Missing content', size: 'Wrong size', digest: 'Wrong digest'};

const REPOSITORY_EVENTS = ['repository.created', 'repository.deleted'];

export function allOfType(type: RepositoryType): string {
	return `All ${TYPE_INFO[type].label}`;
}

/** The selected types and repositories in words, many single repositories are only counted. Empty if all repositories are included. */
export function scopeTexts({repositories, repositoryTypes}: Pick<MailNotification, 'repositories' | 'repositoryTypes'>): string[] {
	const names = repositories ?? [];
	return [...(repositoryTypes ?? []).map(allOfType), ...(names.length > 3 ? [`${names.length} repositories`] : names)];
}

/** The conditions of an event in words, empty without any. */
export function conditionTexts(event: NotificationEvent): string[] {
	return [
		event.minSeverity && (event.minSeverity === 'critical' ? 'critical' : `${event.minSeverity} or higher`),
		event.mode && (event.mode === 'move' ? 'moved' : 'copied'),
		event.kinds && event.kinds.map(kind => (KINDS[kind] ?? kind).toLowerCase()).join(', '),
		event.types && event.types.map(type => TYPE_INFO[type as keyof typeof TYPE_INFO]?.label ?? type).join(', '),
		event.pattern?.trim(),
	].filter((text): text is string => Boolean(text));
}

function eventProblem(event: NotificationEvent): string | undefined {
	const pattern = event.pattern?.trim() ?? '';
	if (/[\s\\]/.test(pattern) || pattern.startsWith('/')) {
		return 'The pattern must not contain spaces or backslashes or start with a slash';
	}
	return event.kinds?.length === 0 ? 'Select at least one kind of problem' : event.types?.length === 0 ? 'Select at least one repository type' : undefined;
}

/**
 * Builds a mail notification step by step, or edits one when it is given: its name, its repositories, its events, the conditions of every event and a review.
 */
export function NotificationDialog({notification, options, onClose, onSaved}: { notification?: MailNotification; options: NotificationOptions; onClose: () => void; onSaved: () => void }) {
	const repositories = useAsync(() => api.repositories(), []);
	const [step, setStep] = useState<string>(GENERAL);
	const [visited, setVisited] = useState<string[]>([GENERAL]);
	const [name, setName] = useState(notification?.name ?? '');
	const [description, setDescription] = useState(notification?.description ?? '');
	const [all, setAll] = useState(!notification || notification.repositories === null);
	const [names, setNames] = useState<string[]>(notification?.repositories ?? []);
	const [types, setTypes] = useState<RepositoryType[]>(notification?.repositoryTypes ?? []);
	const [ownChanges, setOwnChanges] = useState(notification?.ownChanges ?? false);
	const [events, setEvents] = useState<string[]>(notification?.events.map(event => event.event) ?? []);
	// The conditions of an event that is unticked are kept until the dialog closes
	const [conditions, setConditions] = useState<Record<string, NotificationEvent>>(() => Object.fromEntries((notification?.events ?? []).map(event => [event.event, event])));
	const [discarding, setDiscarding] = useState(false);
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();
	
	const chosen = options.events.filter(event => events.includes(event));
	const steps: string[] = [GENERAL, REPOSITORIES, EVENTS, ...chosen, REVIEW];
	const position = steps.indexOf(step);
	// A repository whose type is included as a whole does not have to be named
	const single = names.filter(repository => !types.some(type => repositories.data?.find(entry => repositoryRef(entry) === repository)?.type === type));
	const scope = {repositories: all ? null : single, repositoryTypes: all ? null : types};
	const conditionsOf = (event: string): NotificationEvent => conditions[event] ?? {event};
	const problemOf = (entry: string): string | undefined => {
		if (entry === GENERAL) {
			return !name.trim() ? 'Enter a name' : undefined;
		}
		if (entry === REPOSITORIES) {
			return !all && scopeTexts(scope).length === 0 ? 'Select at least one repository or type' : undefined;
		}
		if (entry === EVENTS) {
			return chosen.length === 0 ? 'Select at least one event' : undefined;
		}
		return entry === REVIEW ? undefined : eventProblem(conditionsOf(entry));
	};
	const state = JSON.stringify([name, description, all, names, types, ownChanges, chosen.map(event => [event, conditionTexts(conditionsOf(event))])]);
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
		const body = {
			name: name.trim(), description: description.trim() || null, active: notification?.active ?? true, ...scope, ownChanges,
			events: chosen.map(event => ({...conditionsOf(event), pattern: conditionsOf(event).pattern?.trim() || null})),
		};
		try {
			await (notification ? api.replaceNotification(notification.id, body) : api.createNotification(body));
			onSaved();
		} catch (e) {
			setError(errorText(e));
			setBusy(false);
		}
	};
	
	const stepButton = (entry: string, label: string, hint: string) => {
		const problem = problemOf(entry);
		const seen = visited.includes(entry) || notification !== undefined;
		const current = entry === step;
		return (
			<button key={entry} type="button" className={`builder-step${current ? ' builder-step-active' : ''}${seen && problem && !current ? ' builder-step-invalid' : ''}`} aria-current={current ? 'step' : undefined}
					disabled={!seen} onClick={() => go(entry)}>
				<span className="builder-step-number">{seen && !current && entry !== REVIEW ? (problem ? '!' : <Icon name="check" size={13}/>) : steps.indexOf(entry) + 1}</span>
				<span className="builder-step-text"><span>{label}</span><small>{seen && problem && !current ? 'Needs attention' : hint}</small></span>
			</button>
		);
	};
	
	const scopeText = all ? 'All I can read' : scopeTexts(scope).join(', ') || 'None selected';
	let page: ReactNode;
	if (step === GENERAL) {
		page = (
			<BuilderPage title="General" description="What the notification is called and whose changes it is about">
				<Field label="Name" hint="Only shown in your list of notifications">
					<input value={name} onChange={e => {
						setError(undefined);
						setName(e.target.value);
					}} autoFocus placeholder="Critical vulnerabilities" maxLength={128}/>
				</Field>
				<Field label="Description" hint="Optional, what the notification is for">
					<textarea value={description} onChange={e => setDescription(e.target.value)} rows={3} maxLength={500} placeholder="Tells the team when a release needs an update"/>
				</Field>
				<Toggle checked={ownChanges} onChange={setOwnChanges} label="Include my own changes" description="Also send a mail about what you published, deleted or changed yourself"/>
			</BuilderPage>
		);
	} else if (step === REPOSITORIES) {
		page = (
			<BuilderPage title="Repositories" description="Which repositories the events come from">
				<Choice label="Repositories" value={all ? 'all' : 'selected'} onChange={value => {
					setError(undefined);
					setAll(value === 'all');
				}} options={[
					{id: 'all', label: 'All repositories', description: 'Every repository you can read, also those you get access to later'},
					{id: 'selected', label: 'Selected repositories', description: 'All repositories of a type, single repositories or both'},
				]}/>
				{!all && (repositories.error ? <ErrorBox error={repositories.error} onRetry={repositories.reload}/> : !repositories.data ? <Spinner/> : (
					<RepositoryPicker repositories={repositories.data} names={names} types={types} onNames={next => {
						setError(undefined);
						setNames(next);
					}} onTypes={next => {
						setError(undefined);
						setTypes(next);
					}}/>
				))}
			</BuilderPage>
		);
	} else if (step === EVENTS) {
		page = (
			<BuilderPage title="Events" description="Every event gets its own step where you can narrow it down">
				<div className="builder-cards">
					{options.events.map(event => (
						<label key={event} className={`builder-card${chosen.includes(event) ? ' builder-card-active' : ''}`}>
							<input type="checkbox" checked={chosen.includes(event)} onChange={() => toggleEvent(event)}/>
							<span><strong>{eventLabel(event)}</strong><small className="muted">{eventDescription(event)}</small></span>
						</label>
					))}
				</div>
			</BuilderPage>
		);
	} else if (step === REVIEW) {
		page = (
			<BuilderPage title="Review" description="Check the notification before it is saved">
				<section className="builder-review">
					<div className="builder-review-header"><h4>General</h4><Button small variant="ghost" type="button" onClick={() => go(GENERAL)}>Edit</Button></div>
					<dl className="details">
						<dt>Name</dt><dd className="break">{name.trim()}</dd>
						{description.trim() && <><dt>Description</dt><dd className="break">{description.trim()}</dd></>}
						<dt>Own changes</dt><dd>{ownChanges ? 'Included' : 'Left out'}</dd>
						<dt>Sent to</dt><dd className="break">{options.email ?? 'No email address yet'}</dd>
					</dl>
				</section>
				<section className="builder-review">
					<div className="builder-review-header"><h4>Repositories</h4><Button small variant="ghost" type="button" onClick={() => go(REPOSITORIES)}>Edit</Button></div>
					<div className="notification-review-scope">
						{all ? 'All repositories you can read' : <>
							{types.map(type => <span key={type} className="cell-inline"><TypeBadge type={type}/>All repositories, also new ones</span>)}
							{single.length > 0 && <span className="break">{single.join(', ')}</span>}
						</>}
					</div>
				</section>
				<section className="builder-review">
					<div className="builder-review-header"><h4>{chosen.length === 1 ? '1 event' : `${chosen.length} events`}</h4><Button small variant="ghost" type="button" onClick={() => go(EVENTS)}>Edit</Button></div>
					<div className="builder-review-events">
						{chosen.map(entry => (
							<div key={entry}>
								<span>{eventLabel(entry)}<small className="muted break">{conditionTexts(conditionsOf(entry)).join(' · ') || 'Always'}</small></span>
								<Button small variant="ghost" type="button" onClick={() => go(entry)}>Edit</Button>
							</div>
						))}
					</div>
				</section>
			</BuilderPage>
		);
	} else {
		page = <EventPage event={conditionsOf(step)} repositories={(repositories.data ?? []).filter(repository => all || types.includes(repository.type) || names.includes(repositoryRef(repository)))} limited={!all} types={all ? [] : types} onChange={event => {
			setError(undefined);
			setConditions(current => ({...current, [step]: event}));
		}}/>;
	}
	
	return (
		<Modal title={notification ? 'Edit notification' : 'New notification'} onClose={close} size="full" className="notification-modal">
			<form className="builder" noValidate onSubmit={(event: FormEvent) => {
				event.preventDefault();
				next();
			}}>
				<nav className="builder-steps" aria-label="Steps">
					{stepButton(GENERAL, 'General', name.trim() || 'Name and description')}
					{stepButton(REPOSITORIES, 'Repositories', scopeText)}
					{stepButton(EVENTS, 'Events', `${chosen.length} selected`)}
					{chosen.map(event => stepButton(event, eventLabel(event), conditionTexts(conditionsOf(event)).join(' · ') || 'Always'))}
					{stepButton(REVIEW, 'Review', notification ? 'Check and save' : 'Check and create')}
				</nav>
				<div className="builder-page" key={step}>{page}</div>
				<div className="builder-footer">
					<Button onClick={close} disabled={busy} type="button">Cancel</Button>
					<span className="builder-status" role="status">{error ? <span className="builder-error" title={error}>{error}</span> : <span className="muted">Step {position + 1} of {steps.length}</span>}</span>
					<Button type="button" onClick={() => go(steps[position - 1])} disabled={busy || position === 0}><Icon name="chevron-left" size={15}/>Back</Button>
					{notification && step !== REVIEW && <Button type="button" onClick={save} disabled={busy}>{busy ? 'Saving…' : 'Save'}</Button>}
					{step === REVIEW
						? <Button key="save" variant="primary" type="button" className="builder-primary" onClick={save} disabled={busy}>{busy ? 'Saving…' : notification ? 'Save notification' : 'Create notification'}</Button>
						: <Button key="submit" variant="primary" type="submit" className="builder-primary">Next</Button>}
				</div>
			</form>
			{discarding && <ConfirmDialog title="Discard changes" confirmLabel="Discard" message="The changes of this notification were not saved." onConfirm={async () => onClose()} onClose={() => setDiscarding(false)}/>}
		</Modal>
	);
}

/**
 * The step of one event with the conditions its type has.
 *
 * @param repositories The repositories the notification is about, their types decide which examples of patterns are shown
 * @param limited Whether the notification is limited to some repositories
 * @param types The types that are included as a whole
 */
function EventPage({event, repositories, limited, types: included, onChange}: { event: NotificationEvent; repositories: Repository[]; limited: boolean; types: RepositoryType[]; onChange: (event: NotificationEvent) => void }) {
	const types = REPOSITORY_TYPES.filter(type => included.includes(type) || repositories.some(repository => repository.type === type));
	return (
		<BuilderPage title={eventLabel(event.event)} description={eventDescription(event.event)}>
			{event.event === 'vulnerability.found' && (
				<Field label="Minimum severity" hint="A scan is mailed if its worst new finding is at least this severe">
					<Select label="Minimum severity" value={event.minSeverity ?? ''} onChange={value => onChange({...event, minSeverity: value || null})} options={[
						{value: '', label: 'Any severity'},
						...SEVERITIES.filter(severity => severity !== 'unknown').map(severity => ({value: severity as string, label: severity[0].toUpperCase() + severity.substring(1)})),
					]}/>
				</Field>
			)}
			{event.event === 'package.promoted' && (
				<Field label="Promotion" hint="A moved version is deleted from the repository it came from">
					<Select label="Promotion" value={event.mode ?? ''} onChange={value => onChange({...event, mode: value || null})} options={[
						{value: '', label: 'Copied or moved'},
						{value: 'copy', label: 'Only copied'},
						{value: 'move', label: 'Only moved'},
					]}/>
				</Field>
			)}
			{event.event === 'integrity.problem' && (
				<ConditionList label="Kinds of problems" all={Object.entries(KINDS).map(([value, label]) => ({value, label}))} selected={event.kinds ?? null} onChange={kinds => onChange({...event, kinds})}/>
			)}
			{REPOSITORY_EVENTS.includes(event.event) ? (
				<ConditionList label="Repository types" all={REPOSITORY_TYPES.map(type => ({value: type, label: TYPE_INFO[type].label}))} selected={event.types ?? null} onChange={kinds => onChange({...event, types: kinds})}/>
			) : (
				<Field label="Packages or paths" hint="Optional, only what matches the pattern. * matches within a segment, ** across segments">
					<input value={event.pattern ?? ''} onChange={e => onChange({...event, pattern: e.target.value})} className="mono" placeholder="Everything" maxLength={256}/>
				</Field>
			)}
			{!REPOSITORY_EVENTS.includes(event.event) && types.length > 0 && (
				<dl className="details">
					{types.map(type => [
						<dt key={type}>{TYPE_INFO[type].label}</dt>,
						<dd key={`${type}-hint`} className="small muted">Matches {PATTERN_HINTS[type].subject}, e.g. <code>{PATTERN_HINTS[type].example}</code></dd>,
					])}
				</dl>
			)}
			{event.event === 'repository.created' && limited && (
				<p className="muted small">{included.length > 0 ? `Only new repositories of the selected types are mailed: ${included.map(type => TYPE_INFO[type].label).join(', ')}.`
					: 'A new repository can not be selected yet, so this event ignores the selected repositories.'}</p>
			)}
		</BuilderPage>
	);
}

/**
 * The repositories grouped by type. A type can be included as a whole, its repositories are then ticked and those created later are included as well.
 */
function RepositoryPicker({repositories, names, types, onNames, onTypes}: { repositories: Repository[]; names: string[]; types: RepositoryType[]; onNames: (names: string[]) => void; onTypes: (types: RepositoryType[]) => void }) {
	const [search, setSearch] = useState('');
	const term = search.trim().toLowerCase();
	// Types without a repository come last, they can be included for the repositories to come
	const groups = REPOSITORY_TYPES.map(type => {
		const all = sortRepositories(repositories.filter(repository => repository.type === type));
		const named = term === '' || TYPE_INFO[type].label.toLowerCase().includes(term);
		return {type, total: all.length, named, shown: named ? all : all.filter(repository => `${repository.name} ${repository.description ?? ''}`.toLowerCase().includes(term))};
	}).filter(group => group.named || group.shown.length > 0).sort((a, b) => Number(a.total === 0) - Number(b.total === 0));
	const toggleName = (name: string) => onNames(names.includes(name) ? names.filter(entry => entry !== name) : [...names, name]);
	const toggleType = (type: RepositoryType) => onTypes(types.includes(type) ? types.filter(entry => entry !== type) : [...types, type]);
	return (
		<div className="repository-picker">
			<SearchField value={search} onChange={setSearch} placeholder="Filter repositories and types"/>
			{groups.length === 0 && <Empty title="No matches">No repository or type matches the filter.</Empty>}
			{groups.map(({type, total, shown}) => {
				const included = types.includes(type);
				const picked = repositories.filter(repository => repository.type === type && names.includes(repositoryRef(repository))).length;
				const count = total === 1 ? '1 repository' : `${total} repositories`;
				return (
					<section key={type} className={`repository-group${included ? ' repository-group-active' : ''}`}>
						<label className="repository-group-header">
							<TypeIcon type={type} size={30}/>
							<span className="repository-group-title">
								<strong>{TYPE_INFO[type].label}</strong>
								<small className="muted">{included ? (total === 0 ? 'Every new repository' : `${count} and every new one`) : total === 0 ? 'No repository yet' : picked > 0 ? `${picked} of ${total} selected` : count}</small>
							</span>
							<span className="small">All, also new ones</span>
							<input type="checkbox" checked={included} onChange={() => toggleType(type)} aria-label={`All ${TYPE_INFO[type].label} repositories, also new ones`}/>
						</label>
						{shown.length > 0 && (
							<div className="repository-group-list">
								{shown.map(repository => (
									<label key={repositoryRef(repository)} className="repository-option">
										<input type="checkbox" checked={included || names.includes(repositoryRef(repository))} disabled={included} onChange={() => toggleName(repositoryRef(repository))}/>
										<span className="repository-option-text">
											<span>{repository.name}</span>
											{repository.description && <small className="muted" title={repository.description}>{repository.description}</small>}
										</span>
										{repository.kind !== 'LOCAL' && <Badge>{repository.kind.toLowerCase()}</Badge>}
									</label>
								))}
							</div>
						)}
					</section>
				);
			})}
		</div>
	);
}

/**
 * Checkboxes of which all are ticked while the condition is not set.
 */
function ConditionList({label, all, selected, onChange}: { label: string; all: { value: string; label: string }[]; selected: string[] | null; onChange: (selected: string[] | null) => void }) {
	const toggle = (value: string) => {
		const current = selected ?? all.map(entry => entry.value);
		const next = all.map(entry => entry.value).filter(entry => entry === value ? !current.includes(entry) : current.includes(entry));
		onChange(next.length === all.length ? null : next);
	};
	return (
		<Field group label={label}>
			<div className="checkbox-list">
				{all.map(entry => (
					<label key={entry.value}>
						<input type="checkbox" checked={selected === null || selected.includes(entry.value)} onChange={() => toggle(entry.value)}/>
						<span>{entry.label}</span>
					</label>
				))}
			</div>
		</Field>
	);
}
