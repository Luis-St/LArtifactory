import type {WebhookEventInfo, WebhookEventValue, WebhookPayload} from './types';

/** A json value as the server sends and receives it. */
export type Json = null | boolean | number | string | Json[] | { [key: string]: Json };

export type NodeKind = 'text' | 'number' | 'boolean' | 'null' | 'object' | 'list' | 'repeat';

/**
 * A value of the body in the builder. Unlike json it keeps what is not valid yet, e.g. two fields of the same name while one is renamed.
 */
export interface TemplateNode {
	id: number;
	kind: NodeKind;
	/** The name in the surrounding object, unused in a list */
	name: string;
	/** The content of a text or a number, or the list a repeat goes through */
	text: string;
	checked: boolean;
	/** The fields or entries, a repeat has the one entry that is sent for every entry of its list */
	children: TemplateNode[];
}

/** The body of one event, the standard one unless custom is set. The template is kept while it is switched off. */
export interface PayloadDraft {
	custom: boolean;
	root: TemplateNode;
	/** The text of the json editor, null while the builder is used */
	raw: string | null;
}

export type PayloadDrafts = Record<string, PayloadDraft>;

const EVENT_LABELS: Record<string, string> = {
	'artifact.published': 'Artifact published',
	'artifact.deleted': 'Artifact deleted',
	'package.deleted': 'Package deleted',
	'package.promoted': 'Package promoted',
	'package.tagged': 'Image tagged',
	'repository.created': 'Repository created',
	'repository.deleted': 'Repository deleted',
	'integrity.problem': 'Integrity problem',
	'vulnerability.found': 'Vulnerability found',
	'ping': 'Test delivery',
};

export function eventLabel(event: string): string {
	return EVENT_LABELS[event] ?? event;
}

const EVENT_DESCRIPTIONS: Record<string, string> = {
	'artifact.published': 'A file was uploaded to a repository',
	'artifact.deleted': 'A file was deleted from a repository',
	'package.deleted': 'A package or one of its versions was deleted',
	'package.promoted': 'A version was copied or moved into another repository',
	'package.tagged': 'A tag of a Docker image was created or moved',
	'repository.created': 'A new repository was created',
	'repository.deleted': 'A repository was deleted with its content',
	'integrity.problem': 'A stored file is missing or damaged',
	'vulnerability.found': 'A scan found new vulnerabilities in a version',
};

export function eventDescription(event: string): string {
	return EVENT_DESCRIPTIONS[event] ?? event;
}

let nextId = 1;

export function createNode(kind: NodeKind, name = '', text = ''): TemplateNode {
	return {id: nextId++, kind, name, text, checked: false, children: []};
}

export function isContainer(node: TemplateNode): boolean {
	return node.kind === 'object' || node.kind === 'list' || node.kind === 'repeat';
}

export function fromJson(value: Json, name = ''): TemplateNode {
	if (value === null) {
		return createNode('null', name);
	}
	if (typeof value === 'string') {
		return createNode('text', name, value);
	}
	if (typeof value === 'number') {
		return createNode('number', name, String(value));
	}
	if (typeof value === 'boolean') {
		return {...createNode('boolean', name), checked: value};
	}
	if (!Array.isArray(value) && Object.keys(value).length === 2 && typeof value.$each === 'string' && value.$item !== undefined) {
		return {...createNode('repeat', name, value.$each), children: [fromJson(value.$item)]};
	}
	return Array.isArray(value)
		? {...createNode('list', name), children: value.map(child => fromJson(child))}
		: {...createNode('object', name), children: Object.entries(value).map(([key, child]) => fromJson(child, key))};
}

export function toJson(node: TemplateNode): Json {
	switch (node.kind) {
		case 'text':
			return node.text;
		case 'number':
			return Number(node.text);
		case 'boolean':
			return node.checked;
		case 'null':
			return null;
		case 'list':
			return node.children.map(toJson);
		case 'repeat':
			return {$each: node.text, $item: node.children.length > 0 ? toJson(node.children[0]) : null};
		case 'object':
			return Object.fromEntries(node.children.map(child => [child.name.trim(), toJson(child)]));
	}
}

/** Copies a node with new ids, so both copies can be edited. */
export function cloneNode(node: TemplateNode): TemplateNode {
	return {...node, id: nextId++, children: node.children.map(cloneNode)};
}

//region Tree changes
export function updateNode(root: TemplateNode, id: number, change: (node: TemplateNode) => TemplateNode): TemplateNode {
	return root.id === id ? change(root) : {...root, children: root.children.map(child => updateNode(child, id, change))};
}

/** Replaces a node by any number of nodes, none removes it. */
export function replaceNode(root: TemplateNode, id: number, replace: (node: TemplateNode) => TemplateNode[]): TemplateNode {
	return {...root, children: root.children.flatMap(child => child.id === id ? replace(child) : [replaceNode(child, id, replace)])};
}

export function moveNode(root: TemplateNode, id: number, step: -1 | 1): TemplateNode {
	const index = root.children.findIndex(child => child.id === id);
	if (index < 0) {
		return {...root, children: root.children.map(child => moveNode(child, id, step))};
	}
	const target = index + step;
	if (target < 0 || target >= root.children.length) {
		return root;
	}
	const children = [...root.children];
	[children[index], children[target]] = [children[target], children[index]];
	return {...root, children};
}

/** A name that is still free in the object, an empty name stays empty. */
export function freeName(parent: TemplateNode, name: string): string {
	let free = name;
	for (let i = 2; name && parent.children.some(child => child.name.trim() === free); i++) {
		free = `${name}${i}`;
	}
	return free;
}

export function findNode(root: TemplateNode, id: number): TemplateNode | undefined {
	return root.id === id ? root : root.children.map(child => findNode(child, id)).find(Boolean);
}
//endregion

//region Placeholders, the same rules as WebhookPayloads of the server
const PATTERN = '\\{\\{\\s*([A-Za-z0-9]+(?:\\.[A-Za-z0-9_-]+)*)\\s*}}';
const NUMBER = /^-?(0|[1-9]\d*)(\.\d+)?([eE][+-]?\d+)?$/;

function resolve(path: string, samples: Map<string, Json>): Json {
	const [name, ...keys] = path.split('.');
	let value: Json | undefined = samples.get(name);
	for (const key of keys) {
		if (Array.isArray(value)) {
			value = /^\d{1,6}$/.test(key) ? value[Number(key)] : undefined;
		} else {
			value = value !== null && typeof value === 'object' && Object.hasOwn(value, key) ? value[key] : undefined;
		}
	}
	return value ?? null;
}

function fill(template: Json, samples: Map<string, Json>): Json {
	if (template !== null && typeof template === 'object' && !Array.isArray(template) && typeof template.$each === 'string' && '$item' in template) {
		const entries = resolve(template.$each, samples);
		return Array.isArray(entries) ? entries.map(entry => fill(template.$item, new Map(samples).set('item', entry))) : [];
	}
	if (Array.isArray(template)) {
		return template.map(child => fill(child, samples));
	}
	if (template !== null && typeof template === 'object') {
		return Object.fromEntries(Object.entries(template).map(([key, child]) => [key, fill(child, samples)]));
	}
	if (typeof template !== 'string') {
		return template;
	}
	const whole = new RegExp(`^${PATTERN}$`).exec(template.trim());
	if (whole) {
		return resolve(whole[1], samples);
	}
	return template.replace(new RegExp(PATTERN, 'g'), (_, path: string) => {
		const value = resolve(path, samples);
		return value === null ? '' : typeof value === 'string' ? value : JSON.stringify(value);
	});
}

export function preview(template: Json, values: WebhookEventValue[]): string {
	return JSON.stringify(fill(template, new Map(values.map(value => [value.name, JSON.parse(value.sample) as Json]))), null, 2);
}

function unknownPlaceholder(text: string, values: WebhookEventValue[]): string | undefined {
	return [...text.matchAll(new RegExp(PATTERN, 'g'))].map(match => match[1].split('.')[0]).find(name => !values.some(value => value.name === name));
}

function sampleOf(path: string, values: WebhookEventValue[]): Json {
	return resolve(path, new Map(values.map(value => [value.name, JSON.parse(value.sample) as Json])));
}

/** The placeholder a text consists of, if it is nothing else. */
export function onlyPlaceholder(text: string): string | undefined {
	return new RegExp(`^${PATTERN}$`).exec(text.trim())?.[1];
}

/** The values inside of a repeated entry: those around it and the entry itself. */
export function itemValues(list: string, values: WebhookEventValue[]): WebhookEventValue[] {
	const entries = sampleOf(list, values);
	return [
		{name: 'item', description: `The current entry of ${list || 'the list'}`, standard: false, sample: JSON.stringify(Array.isArray(entries) ? entries[0] ?? null : null)},
		...values.filter(value => value.name !== 'item'),
	];
}

/** The lists that can be repeated. */
export function listPaths(values: WebhookEventValue[]): string[] {
	return values.flatMap(valuePaths).filter(entry => Array.isArray(entry.sample)).map(entry => entry.path);
}

/** The values the node with the id can use, a repeat around it adds its entry. */
export function valuesAt(root: TemplateNode, id: number, values: WebhookEventValue[]): WebhookEventValue[] {
	const child = root.children.find(entry => findNode(entry, id));
	return child ? valuesAt(child, id, root.kind === 'repeat' ? itemValues(root.text, values) : values) : values;
}

/** Whether a value has something inside that can be customized field by field. */
export function isExpandable(path: string, values: WebhookEventValue[]): boolean {
	const sample = sampleOf(path, values);
	return Array.isArray(sample) ? sample.length > 0 : sample !== null && typeof sample === 'object';
}

/** The template of a value with every field of its own: an object with its fields, a repeat for a list. */
export function expandValue(path: string, values: WebhookEventValue[]): Json {
	const expand = (current: string, sample: Json): Json => {
		if (Array.isArray(sample)) {
			return sample.length > 0 ? {$each: current, $item: expand('item', sample[0])} : `{{${current}}}`;
		}
		return sample !== null && typeof sample === 'object'
			? Object.fromEntries(Object.entries(sample).map(([key, child]) => [key, expand(`${current}.${key}`, child)]))
			: `{{${current}}}`;
	};
	return expand(path, sampleOf(path, values));
}
//endregion

//region Urls, the same rules as WebhookPayloads of the server
export function pathProblem(path: string): string | undefined {
	const text = path.trim();
	if (text.includes('://') || text.includes('#') || text.split('?')[0].split('/').includes('..')) {
		return 'The sub URL must be a path below the payload URL, without ".." and "#"';
	}
	return /[^A-Za-z0-9\-._~:/?@!$&'()*+,;=%]|%(?![0-9A-Fa-f]{2})/.test(text) ? 'The sub URL has characters that are not allowed in a URL' : undefined;
}

export function joinUrl(base: string, path: string): string {
	const text = path.trim();
	if (!text || text === '/') {
		return base;
	}
	const [url, query] = base.split('#')[0].split(/\?(.*)/s);
	const [appended, more] = (/^[/?]/.test(text) ? text : `/${text}`).split(/\?(.*)/s);
	const queries = [query, more].filter(Boolean).join('&');
	return `${appended ? url.replace(/\/+$/, '') + appended : url}${queries ? `?${queries}` : ''}`;
}
//endregion

/** What is wrong with the values of a template, by the id of the node. */
export function nodeProblems(root: TemplateNode, values: WebhookEventValue[]): Map<number, string> {
	const problems = new Map<number, string>();
	const visit = (node: TemplateNode, values: WebhookEventValue[]) => {
		const inside = node.kind === 'repeat' ? itemValues(node.text, values) : values;
		const names = new Set<string>();
		for (const child of node.children) {
			const name = child.name.trim();
			if (node.kind === 'object' && !name) {
				problems.set(child.id, 'The field needs a name');
			} else if (node.kind === 'object' && names.has(name)) {
				problems.set(child.id, `"${name}" is already used in this object`);
			}
			names.add(name);
			visit(child, inside);
		}
		const unknown = node.kind === 'text' ? unknownPlaceholder(node.text, values) : undefined;
		if (unknown && !problems.has(node.id)) {
			problems.set(node.id, `This event has no value "${unknown}"`);
		}
		if (node.kind === 'repeat' && !Array.isArray(sampleOf(node.text, values)) && !problems.has(node.id)) {
			problems.set(node.id, node.text ? `"${node.text}" is not a list of this event` : 'Choose the list to repeat');
		}
		if (node.kind === 'number' && !NUMBER.test(node.text.trim()) && !problems.has(node.id)) {
			problems.set(node.id, 'Not a valid number');
		}
	};
	visit(root, values);
	return problems;
}

/** Reads the text of the json editor. */
export function parseRaw(raw: string): { root: TemplateNode } | { error: string } {
	try {
		const value = JSON.parse(raw) as Json;
		return value !== null && typeof value === 'object' ? {root: fromJson(value)} : {error: 'The body must be an object or a list'};
	} catch (e) {
		return {error: e instanceof Error ? e.message : String(e)};
	}
}

/** The first problem that keeps a draft from being saved. */
export function draftProblem(draft: PayloadDraft | undefined, values: WebhookEventValue[]): string | undefined {
	if (!draft?.custom) {
		return undefined;
	}
	if (draft.raw !== null) {
		const parsed = parseRaw(draft.raw);
		if ('error' in parsed) {
			return parsed.error;
		}
	}
	return nodeProblems(draft.root, values).values().next().value;
}

export function toDrafts(payloads: WebhookPayload[]): PayloadDrafts {
	return Object.fromEntries(payloads.flatMap(payload => payload.template === null || payload.template === undefined ? [] : [[payload.event, {custom: true, root: fromJson(payload.template), raw: null}]]));
}

export function toPayloads(events: readonly string[], drafts: PayloadDrafts, paths: Record<string, string>): WebhookPayload[] {
	return events.map(event => ({event, path: paths[event]?.trim() || undefined, template: drafts[event]?.custom ? toJson(drafts[event].root) : undefined}))
		.filter(payload => payload.path !== undefined || payload.template !== undefined);
}

export function standardTemplate(values: WebhookEventValue[]): Json {
	return Object.fromEntries(values.filter(value => value.standard).map(value => [value.name, expandValue(value.name, values)]));
}

/** The values with the paths into their samples, e.g. vulnerabilities.0.id, so what is inside of a value can be found and inserted too. */
export function valuePaths(value: WebhookEventValue): { path: string; sample: Json }[] {
	const paths: { path: string; sample: Json }[] = [];
	const visit = (path: string, sample: Json) => {
		paths.push({path, sample});
		if (sample !== null && typeof sample === 'object') {
			Object.entries(sample).forEach(([key, child]) => visit(`${path}.${key}`, child));
		}
	};
	visit(value.name, JSON.parse(value.sample) as Json);
	return paths;
}

//region Starting points
const MESSAGES: Record<string, string> = {
	'artifact.published': '{{target}} was published to {{repository}}',
	'artifact.deleted': '{{target}} was deleted from {{repository}}',
	'package.deleted': '{{target}} was deleted from {{repository}}',
	'package.promoted': '{{target}} was promoted from {{source}} to {{repository}}',
	'package.tagged': '{{target}} was pushed to {{repository}} ({{digest}})',
	'repository.created': 'The {{type}} repository {{repository}} was created by {{actor}}',
	'repository.deleted': 'The {{type}} repository {{repository}} was deleted by {{actor}}',
	'integrity.problem': '{{target}} in {{repository}} is damaged ({{kind}})',
	'vulnerability.found': '{{count}} new vulnerabilities in {{target}} of {{repository}}, highest severity {{severity}}',
};

export function presets(info: WebhookEventInfo): { label: string; template: Json }[] {
	const message = MESSAGES[info.event] ?? '{{event}}: {{target}}';
	// What is inside of the details is offered as values of its own too
	return [
		{label: 'Default fields', template: standardTemplate(info.values)},
		{label: 'All values', template: Object.fromEntries(info.values.filter(value => value.name !== 'details').map(value => [value.name, expandValue(value.name, info.values)]))},
		{label: 'Discord message', template: {content: message}},
		{label: 'Discord embed', template: {embeds: [{title: eventLabel(info.event), description: message, color: 5195493, timestamp: '{{timestamp}}'}]}},
		{label: 'Slack message', template: {text: message}},
		{label: 'Empty body', template: {}},
	];
}
//endregion
