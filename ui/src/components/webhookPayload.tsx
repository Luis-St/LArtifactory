import {useRef, useState} from 'react';
import {api} from '../api';
import {useAsync} from '../hooks';
import type {WebhookEventValue, WebhookPayload, WebhookPayloadField} from '../types';
import {Icon} from './icons';
import {Badge, CodeBlock, ErrorBox, Menu, Spinner, Toggle} from './ui';

/** The fields of the custom payloads by event, an event without an entry has the standard payload. */
export type PayloadDrafts = Record<string, WebhookPayloadField[]>;

const PLACEHOLDER = /\{\{\s*([A-Za-z0-9]+)\s*}}/g;
const ONLY_PLACEHOLDER = /^\{\{\s*([A-Za-z0-9]+)\s*}}$/;

export function toDrafts(payloads: WebhookPayload[]): PayloadDrafts {
	return Object.fromEntries(payloads.map(payload => [payload.event, payload.fields]));
}

function standardFields(values: WebhookEventValue[]): WebhookPayloadField[] {
	return values.filter(value => value.standard).map(value => ({name: value.name, value: `{{${value.name}}}`}));
}

/**
 * Renders the payload with the sample values the way the server does: a value that is only a placeholder keeps its json type, dots in a name nest objects.
 */
function preview(fields: WebhookPayloadField[], values: WebhookEventValue[]): string {
	const samples = new Map<string, unknown>(values.map(value => [value.name, JSON.parse(value.sample)]));
	const text = (sample: unknown) => sample === null || sample === undefined ? '' : typeof sample === 'string' ? sample : JSON.stringify(sample);
	const body = new Map<string, unknown>();
	for (const field of fields) {
		const only = ONLY_PLACEHOLDER.exec(field.value.trim());
		const value = only ? samples.get(only[1]) ?? null : field.value.replace(PLACEHOLDER, (_, name: string) => text(samples.get(name)));
		const path = field.name.trim().split('.');
		let parent = body;
		for (const part of path.slice(0, -1)) {
			const child = parent.get(part);
			const next = child instanceof Map ? child as Map<string, unknown> : new Map<string, unknown>();
			parent.set(part, next);
			parent = next;
		}
		parent.set(path[path.length - 1], value);
	}
	return JSON.stringify(body, (_, value) => value instanceof Map ? Object.fromEntries(value) : value, 2);
}

/**
 * Lists the events with a small builder for the request body of each one, only one builder is open at a time.
 */
export function PayloadBuilder({events, label, payloads, onChange}: { events: string[]; label: (event: string) => string; payloads: PayloadDrafts; onChange: (payloads: PayloadDrafts) => void }) {
	const infos = useAsync(() => api.webhookEvents(), []);
	const [open, setOpen] = useState<string | null>(null);
	
	if (infos.error) {
		return <ErrorBox error={infos.error} onRetry={infos.reload}/>;
	}
	if (!infos.data) {
		return <Spinner rows={2}/>;
	}
	const known = infos.data;
	return (
		<div className="payload-list">
			{events.map(event => {
				const fields = payloads[event] ?? [];
				return (
					<div key={event} className="payload-event">
						<button type="button" className="payload-header" aria-expanded={open === event} onClick={() => setOpen(current => current === event ? null : event)}>
							<Icon name="chevron-down" size={14}/>
							<span>{label(event)}</span>
							{fields.length > 0 ? <Badge tone="accent">{fields.length === 1 ? '1 field' : `${fields.length} fields`}</Badge> : <span className="faint small">standard</span>}
						</button>
						{open === event && <EventPayload values={known.find(info => info.event === event)?.values ?? []} fields={fields} onChange={next => onChange({...payloads, [event]: next})}/>}
					</div>
				);
			})}
		</div>
	);
}

/**
 * The builder of one event, no fields stand for the standard payload.
 */
function EventPayload({values, fields, onChange}: { values: WebhookEventValue[]; fields: WebhookPayloadField[]; onChange: (fields: WebhookPayloadField[]) => void }) {
	const inputs = useRef<(HTMLInputElement | null)[]>([]);
	const custom = fields.length > 0;
	const standard = standardFields(values);
	
	const change = (index: number, field: Partial<WebhookPayloadField>) => onChange(fields.map((entry, position) => position === index ? {...entry, ...field} : entry));
	const insert = (index: number, name: string) => {
		const value = fields[index].value;
		// The input keeps its selection while the menu is open, so the placeholder lands where the cursor was
		const start = inputs.current[index]?.selectionStart ?? value.length;
		const end = inputs.current[index]?.selectionEnd ?? start;
		change(index, {value: `${value.slice(0, start)}{{${name}}}${value.slice(end)}`});
	};
	const add = (name: string, value: string) => {
		// A name can only be used once, so a value that is added again gets a free one
		let free = name;
		for (let i = 2; name && fields.some(field => field.name.trim() === free); i++) {
			free = `${name}${i}`;
		}
		onChange([...fields, {name: free, value}]);
	};
	
	return (
		<div className="payload-body">
			<Toggle checked={custom} onChange={checked => onChange(checked ? standard : [])} label="Custom payload" description="Choose the fields of the request body"/>
			{custom && fields.map((field, index) => (
				<div key={index} className="payload-row">
					<input value={field.name} onChange={event => change(index, {name: event.target.value})} aria-label="Field name" placeholder="name" required maxLength={128}/>
					<input ref={element => {
						inputs.current[index] = element;
					}} value={field.value} onChange={event => change(index, {value: event.target.value})} aria-label={`Value of ${field.name || 'the field'}`} placeholder="Text or {{value}}" maxLength={2048}/>
					<Menu label="Insert a value" trigger={<span className="icon-btn" title="Insert a value"><Icon name="plus" size={15}/></span>}
						  items={values.map(value => ({label: value.name, onSelect: () => insert(index, value.name)}))}/>
					<button type="button" className="icon-btn" aria-label="Remove field" title="Remove field" onClick={() => onChange(fields.filter((_, position) => position !== index))}><Icon name="trash" size={15}/></button>
				</div>
			))}
			{custom && (
				<>
					<div>
						<Menu label="Add field" align="start" trigger={<span className="btn btn-secondary btn-small"><Icon name="plus" size={14}/>Add field</span>} items={[
							...values.map(value => ({label: value.name, onSelect: () => add(value.name, `{{${value.name}}}`)})),
							{label: 'Own text', onSelect: () => add('', '')},
						]}/>
					</div>
					<small className="muted">
						A value can mix text and placeholders, e.g. <code>{'New event in {{repository}}'}</code>. Dots in a name nest objects, e.g. <code>data.version</code>.
					</small>
				</>
			)}
			<CodeBlock title="Preview with sample values" code={preview(custom ? fields : standard, values)}/>
		</div>
	);
}
