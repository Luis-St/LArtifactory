import {type KeyboardEvent, useEffect, useId, useLayoutEffect, useRef, useState} from 'react';
import type {WebhookEventInfo, WebhookEventValue} from '../types';
import {
	cloneNode, createNode, draftProblem, expandValue, eventDescription, eventLabel, findNode, freeName, fromJson, isContainer, isExpandable, itemValues, joinUrl, type Json, listPaths, moveNode, type NodeKind, nodeProblems, onlyPlaceholder, parseRaw, pathProblem, type PayloadDraft, type PayloadDrafts, presets,
	preview, replaceNode, standardTemplate, type TemplateNode, toJson, updateNode, valuePaths, valuesAt,
} from '../webhookTemplate';
import {Icon} from './icons';
import {Select} from './Select';
import {CodeBlock, Menu, Segmented, Tabs} from './ui';

const KINDS: { value: NodeKind; label: string }[] = [
	{value: 'text', label: 'Text'},
	{value: 'number', label: 'Number'},
	{value: 'boolean', label: 'Boolean'},
	{value: 'null', label: 'Null'},
	{value: 'object', label: 'Object'},
	{value: 'list', label: 'List'},
	{value: 'repeat', label: 'Repeat'},
];

type TextControl = HTMLInputElement | HTMLTextAreaElement;

/**
 * Two or more options of which one is picked, each with an explanation.
 */
export function Choice<T extends string>({label, value, onChange, options}: { label: string; value: T; onChange: (value: T) => void; options: { id: T; label: string; description: string }[] }) {
	const name = useId();
	return (
		<div className="builder-choice" role="radiogroup" aria-label={label}>
			{options.map(option => (
				<label key={option.id} className={`builder-card${option.id === value ? ' builder-card-active' : ''}`}>
					<input type="radio" name={name} checked={option.id === value} onChange={() => onChange(option.id)}/>
					<span><strong>{option.label}</strong><small className="muted">{option.description}</small></span>
				</label>
			))}
		</div>
	);
}

/**
 * The step of one event: its default payload, or a custom one that is edited as a tree or as json next to the values it can use.
 */
export function PayloadPage({info, url, path, onPath, draft, drafts, onChange}: {
	info: WebhookEventInfo;
	url: string;
	path: string;
	onPath: (path: string) => void;
	draft: PayloadDraft | undefined;
	drafts: PayloadDrafts;
	onChange: (draft: PayloadDraft) => void;
}) {
	// The value a click in the list of values inserts into, a text of the tree (its id) or the json editor
	const [selected, setSelected] = useState<number | 'raw' | null>(null);
	const [panel, setPanel] = useState<'values' | 'preview'>('values');
	const control = useRef<TextControl | null>(null);
	const caret = useRef<number | null>(null);
	const custom = draft?.custom ?? false;
	const root = draft?.root ?? null;
	const raw = draft?.raw ?? null;
	const problem = draftProblem(draft, info.values);
	const parsedRaw = raw === null ? null : parseRaw(raw);
	const rawError = parsedRaw !== null && 'error' in parsedRaw;
	
	// The caret belongs behind an inserted placeholder, react would leave it at the end of the text
	useEffect(() => {
		if (caret.current !== null && control.current) {
			control.current.focus();
			control.current.setSelectionRange(caret.current, caret.current);
			caret.current = null;
		}
	});
	
	const setRoot = (next: TemplateNode) => onChange({custom: true, root: next, raw: null});
	const setRaw = (text: string) => {
		const parsed = parseRaw(text);
		onChange({custom: true, root: 'root' in parsed ? parsed.root : root ?? createNode('object'), raw: text});
	};
	const start = (template: Json) => {
		setSelected(null);
		onChange({custom: true, root: fromJson(template), raw: raw === null ? null : JSON.stringify(template, null, 2)});
	};
	// The custom payload is kept while the default one is used, so switching back continues with it
	const setCustom = (next: boolean) => {
		setSelected(null);
		onChange({custom: next, root: root ?? fromJson(standardTemplate(info.values)), raw});
	};
	const setEditor = (editor: 'builder' | 'json') => {
		// The builder can not show json that is not valid, leaving the editor would lose the text
		if (root && !(rawError && editor === 'builder')) {
			setSelected(null);
			onChange({custom: true, root, raw: editor === 'json' ? raw ?? JSON.stringify(toJson(root), null, 2) : null});
		}
	};
	
	const insert = (path: string) => {
		const placeholder = `{{${path}}}`;
		const target = typeof selected === 'number' && root ? findNode(root, selected) : undefined;
		if (control.current && (selected === 'raw' || target?.kind === 'text')) {
			const {value, selectionStart, selectionEnd} = control.current;
			const from = selectionStart ?? value.length;
			const text = value.slice(0, from) + placeholder + value.slice(selectionEnd ?? from);
			caret.current = from + placeholder.length;
			if (selected === 'raw') {
				setRaw(text);
			} else if (root && target) {
				setRoot(updateNode(root, target.id, node => ({...node, text})));
			}
		} else if (root && raw === null) {
			const name = path.split('.').filter(part => !/^\d+$/.test(part)).pop() ?? path;
			setRoot({...root, children: [...root.children, fromJson(expandValue(path, info.values), freeName(root, name))]});
		}
	};
	const select = (id: number | 'raw', element: TextControl) => {
		control.current = element;
		setSelected(id);
	};
	
	const others = Object.entries(drafts).filter(([event, other]) => event !== info.event && other.custom);
	return (
		<div className="payload-page">
			<div className="payload-toolbar">
				<div>
					<h3>{eventLabel(info.event)}</h3>
					<small className="muted">{eventDescription(info.event)}</small>
				</div>
			</div>
			<div className="payload-choice">
				<label className="payload-path">
					<span className="field-label">Sub URL</span>
					<input value={path} onChange={event => onPath(event.target.value)} placeholder="/optional/path" maxLength={512} aria-invalid={pathProblem(path) !== undefined}/>
					<small className={pathProblem(path) ? 'payload-problem' : 'muted'}>{pathProblem(path) ?? <>This event is sent to <code>{joinUrl(url, path)}</code></>}</small>
				</label>
				<Choice label="Payload" value={custom ? 'custom' : 'default'} onChange={value => setCustom(value === 'custom')} options={[
					{id: 'default', label: 'Use the default payload', description: 'Send the fields LArtifactory sends for this event'},
					{id: 'custom', label: 'Customize the payload', description: 'Define every field of the request body yourself'},
				]}/>
			</div>
			{!custom || !root ? (
				<div className="payload-default"><CodeBlock title="Default payload" code={preview(standardTemplate(info.values), info.values)}/></div>
			) : (
				<div className="payload-columns">
					<div className="payload-editor">
						<div className="payload-tools">
							<Segmented label="Editor" value={raw === null ? 'builder' : 'json'} onChange={setEditor} options={[{id: 'builder', label: 'Builder'}, {id: 'json', label: 'JSON'}]}/>
							<Menu label="Start from" trigger={<span className="btn btn-secondary btn-small">Start from<Icon name="chevron-down" size={14}/></span>} items={[
								...presets(info).map(preset => ({label: preset.label, onSelect: () => start(preset.template)})),
								...others.map(([event, other]) => ({label: `Copy of ${eventLabel(event)}`, onSelect: () => start(toJson(other.root))})),
							]}/>
						</div>
						{raw === null ? <Tree root={root} values={info.values} selected={selected} onSelect={select} onChange={setRoot}/> : (
							<>
								<textarea className="payload-raw" spellCheck={false} aria-label="Body as JSON" value={raw} onChange={event => setRaw(event.target.value)} onFocus={event => select('raw', event.target)}/>
								{problem && <small className="payload-problem">{problem}</small>}
								<small className="muted">{'Repeat a list with {"$each": "name of the list", "$item": …}, inside of it {{item}} is the current entry.'}</small>
							</>
						)}
					</div>
					<div className="payload-side">
						<Tabs tabs={[{id: 'values', label: 'Available values'}, {id: 'preview', label: 'Preview'}]} active={panel} onChange={setPanel}/>
						{panel === 'values'
							? <Values values={typeof selected === 'number' ? valuesAt(root, selected, info.values) : info.values} hint={selected === null ? 'Type {{ in a text to pick one of these values, or click one to add it as a field.' : 'Click a value to insert it at the cursor.'} onInsert={insert}/>
							: <CodeBlock title="With sample values" code={rawError ? 'The JSON is not valid' : preview(toJson(root), info.values)}/>}
					</div>
				</div>
			)}
		</div>
	);
}

function sampleText(sample: Json): string {
	return sample === null ? 'null' : typeof sample === 'string' ? sample : JSON.stringify(sample);
}

/**
 * The placeholders of the event with what they stand for, those inside of an object or a list are listed below it once it is expanded.
 */
function Values({values, hint, onInsert}: { values: WebhookEventValue[]; hint: string; onInsert: (path: string) => void }) {
	const [open, setOpen] = useState<string | null>(null);
	return (
		<div className="payload-values">
			<small className="muted">{hint}</small>
			{values.map(value => {
				const [own, ...inner] = valuePaths(value);
				return (
					<div key={value.name}>
						<div className="payload-value-row">
							{/* The text that is edited keeps the focus and with it the position of the cursor */}
							<button type="button" className="payload-value" onMouseDown={event => event.preventDefault()} onClick={() => onInsert(value.name)}>
								<code>{`{{${value.name}}}`}</code>
								<small>{value.description}</small>
								<small className="faint payload-sample">{`e.g. ${sampleText(own.sample)}`}</small>
							</button>
							{inner.length > 0 && (
								<button type="button" className="icon-btn" aria-expanded={open === value.name} aria-label={`Values inside of ${value.name}`} title="Values inside" onMouseDown={event => event.preventDefault()}
										onClick={() => setOpen(current => current === value.name ? null : value.name)}><Icon name="chevron-down" size={14}/></button>
							)}
						</div>
						{open === value.name && inner.map(entry => (
							<button key={entry.path} type="button" className="payload-value payload-value-inner" onMouseDown={event => event.preventDefault()} onClick={() => onInsert(entry.path)}>
								<code>{`{{${entry.path}}}`}</code>
								<small className="faint payload-sample">{`e.g. ${sampleText(entry.sample)}`}</small>
							</button>
						))}
					</div>
				);
			})}
		</div>
	);
}

/**
 * A text that suggests the values of the event once {{ is typed.
 */
function TemplateText({value, values, label, onChange, onFocus}: { value: string; values: WebhookEventValue[]; label: string; onChange: (value: string) => void; onFocus: (element: TextControl) => void }) {
	const input = useRef<HTMLTextAreaElement>(null);
	const popup = useRef<HTMLDivElement>(null);
	const caret = useRef<number | null>(null);
	const id = useId();
	const [query, setQuery] = useState<{ text: string; from: number; to: number } | null>(null);
	const [active, setActive] = useState(0);
	const [position, setPosition] = useState({top: 0, left: 0});
	
	const search = query?.text.toLowerCase() ?? '';
	const matches = query === null ? [] : values.flatMap(entry => valuePaths(entry).map((path, index) => ({...path, description: index === 0 ? entry.description : ''})))
		// The values inside of another one are only listed when they are searched for
		.filter(entry => search ? entry.path.toLowerCase().includes(search) : !entry.path.includes('.'))
		.sort((first, second) => Number(second.path.toLowerCase().startsWith(search)) - Number(first.path.toLowerCase().startsWith(search)));
	const open = matches.length > 0;
	
	const update = (element: HTMLTextAreaElement) => {
		const to = element.selectionStart;
		const typed = /\{\{\s*([A-Za-z0-9._-]*)$/.exec(element.value.slice(0, to));
		setQuery(typed ? {text: typed[1], from: typed.index, to} : null);
		setActive(0);
	};
	const choose = (path: string) => {
		if (query) {
			// Closing braces that are already there belong to the placeholder that is completed
			const rest = value.slice(query.to).replace(/^[A-Za-z0-9._-]*\s*}}/, '');
			caret.current = query.from + path.length + 4;
			onChange(`${value.slice(0, query.from)}{{${path}}}${rest}`);
			setQuery(null);
		}
	};
	
	useLayoutEffect(() => {
		if (caret.current !== null && input.current) {
			input.current.setSelectionRange(caret.current, caret.current);
			caret.current = null;
		}
	});
	useLayoutEffect(() => {
		if (open && input.current && popup.current) {
			const rect = input.current.getBoundingClientRect();
			const height = popup.current.offsetHeight;
			setPosition({
				top: rect.bottom + 4 + height <= window.innerHeight - 8 ? rect.bottom + 4 : Math.max(8, rect.top - 4 - height),
				left: Math.max(8, Math.min(rect.left, window.innerWidth - popup.current.offsetWidth - 8)),
			});
		}
	}, [open, matches.length, value]);
	useEffect(() => {
		popup.current?.querySelector(`[data-index="${active}"]`)?.scrollIntoView({block: 'nearest'});
	}, [active]);
	
	const onKeyDown = (event: KeyboardEvent<HTMLTextAreaElement>) => {
		if (!open) {
			return;
		}
		if (event.key === 'ArrowDown' || event.key === 'ArrowUp') {
			setActive(current => (current + (event.key === 'ArrowDown' ? 1 : -1) + matches.length) % matches.length);
		} else if (event.key === 'Enter' || event.key === 'Tab') {
			choose(matches[active].path);
		} else if (event.key === 'Escape') {
			// Only close the suggestions, not the dialog
			event.stopPropagation();
			setQuery(null);
		} else {
			return;
		}
		event.preventDefault();
	};
	
	return (
		<>
			<textarea ref={input} rows={value.split('\n').length} value={value} aria-label={label} placeholder="Text, type {{ to use a value" autoComplete="off" spellCheck={false}
					  role="combobox" aria-expanded={open} aria-controls={open ? id : undefined} aria-autocomplete="list" aria-activedescendant={open ? `${id}-${active}` : undefined}
					  onChange={event => {
						  onChange(event.target.value);
						  update(event.target);
					  }} onFocus={event => onFocus(event.target)} onBlur={() => setQuery(null)} onClick={() => setQuery(null)} onKeyDown={onKeyDown}/>
			{open && (
				<div ref={popup} id={id} className="select-popup payload-suggestions" role="listbox" aria-label="Values" style={position}>
					{matches.map((entry, index) => (
						<div key={entry.path} id={`${id}-${index}`} data-index={index} role="option" aria-selected={index === active} className={`payload-suggestion${index === active ? ' select-option-active' : ''}`}
							 onMouseEnter={() => setActive(index)} onMouseDown={event => event.preventDefault()} onClick={() => choose(entry.path)}>
							<code>{`{{${entry.path}}}`}</code>
							<small className="muted">{entry.description || sampleText(entry.sample)}</small>
						</div>
					))}
				</div>
			)}
		</>
	);
}

interface TreeProps {
	root: TemplateNode;
	values: WebhookEventValue[];
	selected: number | 'raw' | null;
	onSelect: (id: number, element: TextControl) => void;
	onChange: (root: TemplateNode) => void;
}

function Tree(props: TreeProps) {
	const {root, values, onChange} = props;
	const problems = nodeProblems(root, values);
	return (
		<div className="payload-tree">
			<div className="payload-root">
				<span className="muted">The body is</span>
				<Select label="Kind of the body" value={root.kind} onChange={kind => onChange({...root, kind})} options={[{value: 'object', label: 'an object'}, {value: 'list', label: 'a list'}]}/>
			</div>
			<Children {...props} parent={root} problems={problems}/>
		</div>
	);
}

/** An empty value of a kind, a repeat starts with the first list and all fields of its entries. */
function emptyNode(kind: NodeKind, name: string, values: WebhookEventValue[]): TemplateNode {
	const [list] = kind === 'repeat' ? listPaths(values) : [];
	return list ? fromJson(expandValue(list, values), name) : {...createNode(kind, name), children: kind === 'repeat' ? [createNode('text')] : []};
}

function Children({parent, problems, ...props}: TreeProps & { parent: TemplateNode; problems: Map<number, string> }) {
	const {root, values, onChange} = props;
	const add = (kind: NodeKind) => onChange(updateNode(root, parent.id, node => ({...node, children: [...node.children, emptyNode(kind, '', values)]})));
	return (
		<div className="payload-children">
			{parent.children.map((child, index) => <Row key={child.id} {...props} parent={parent} node={child} index={index} problems={problems}/>)}
			{parent.kind !== 'repeat' && <div className="payload-add">
				<button type="button" className="btn btn-ghost btn-small" onClick={() => add('text')}><Icon name="plus" size={14}/>{parent.kind === 'list' ? 'Entry' : 'Field'}</button>
				<button type="button" className="btn btn-ghost btn-small" onClick={() => add('object')}><Icon name="plus" size={14}/>Object</button>
				<button type="button" className="btn btn-ghost btn-small" onClick={() => add('list')}><Icon name="plus" size={14}/>List</button>
				{listPaths(values).length > 0 && <button type="button" className="btn btn-ghost btn-small" title="Repeat an entry for everything in a list of the event" onClick={() => add('repeat')}><Icon name="plus" size={14}/>Repeat</button>}
			</div>}
		</div>
	);
}

function Row({parent, node, index, problems, ...props}: TreeProps & { parent: TemplateNode; node: TemplateNode; index: number; problems: Map<number, string> }) {
	const {root, values, selected, onSelect, onChange} = props;
	const [collapsed, setCollapsed] = useState(false);
	const problem = problems.get(node.id);
	const label = parent.kind === 'repeat' ? 'each entry' : parent.kind === 'list' ? `entry ${index + 1}` : node.name || 'the field';
	const placeholder = node.kind === 'text' ? onlyPlaceholder(node.text) : undefined;
	const change = (next: Partial<TemplateNode>) => onChange(updateNode(root, node.id, current => ({...current, ...next})));
	const replace = (next: TemplateNode) => onChange(updateNode(root, node.id, () => ({...next, id: node.id})));
	const setKind = (kind: NodeKind) => {
		if (kind === node.kind) {
			return;
		}
		const [item] = node.kind === 'repeat' ? node.children : [];
		if (kind === 'repeat') {
			replace(emptyNode('repeat', node.name, values));
		} else if (item) {
			// What was built for an entry is kept, as the only entry of a list or with its fields as an object
			change({kind, text: '', children: kind === 'list' ? [item] : kind === 'object' && item.kind === 'object' ? item.children : []});
		} else {
			change({
				kind,
				// A value that is turned into an object or a list goes into it instead of being lost
				children: (kind === 'object' || kind === 'list') && node.kind === 'text' && node.text && node.children.length === 0 ? [createNode('text', 'value', node.text)] : node.children,
			});
		}
	};
	return (
		<div className="payload-node">
			<div className={`payload-row${selected === node.id ? ' payload-row-selected' : ''}`}>
				{isContainer(node)
					? <button type="button" className="icon-btn payload-collapse" aria-expanded={!collapsed} aria-label={`${collapsed ? 'Expand' : 'Collapse'} ${label}`} onClick={() => setCollapsed(!collapsed)}><Icon name="chevron-down" size={14}/></button>
					: <span/>}
				{parent.kind !== 'object'
					? <span className="payload-index faint">{parent.kind === 'repeat' ? 'each entry' : index + 1}</span>
					: <input className="payload-name" value={node.name} onChange={event => change({name: event.target.value})} aria-label="Field name" placeholder="name" autoFocus={!node.name}/>}
				<Select label={`Type of ${label}`} value={node.kind} onChange={setKind} options={node.kind === 'repeat' || listPaths(values).length > 0 ? KINDS : KINDS.filter(kind => kind.value !== 'repeat')}/>
				<div className="payload-content">
					{node.kind === 'text' && <TemplateText value={node.text} values={props.values} label={`Value of ${label}`} onChange={text => change({text})} onFocus={element => onSelect(node.id, element)}/>}
					{node.kind === 'number' && <input value={node.text} inputMode="decimal" onChange={event => change({text: event.target.value})} aria-label={`Value of ${label}`} placeholder="0"/>}
					{node.kind === 'boolean' && <Segmented label={`Value of ${label}`} value={node.checked ? 'true' : 'false'} onChange={value => change({checked: value === 'true'})} options={[{id: 'true', label: 'true'}, {id: 'false', label: 'false'}]}/>}
					{node.kind === 'null' && <span className="faint">null</span>}
					{node.kind === 'repeat' && <Select label={`List of ${label}`} value={node.text} onChange={text => change({text, children: [fromJson(expandValue(text, values))].flatMap(next => next.children)})} placeholder="Choose a list"
														   options={listPaths(values).map(path => ({value: path, label: `for each in ${path}`}))}/>}
					{(node.kind === 'object' || node.kind === 'list') && <span className="faint small">{node.children.length} {node.kind === 'list' ? (node.children.length === 1 ? 'entry' : 'entries') : (node.children.length === 1 ? 'field' : 'fields')}</span>}
				</div>
				{parent.kind !== 'repeat' && <>
					<Menu label={`Actions of ${label}`} items={[
						{label: 'Move up', onSelect: () => onChange(moveNode(root, node.id, -1)), disabled: index === 0},
						{label: 'Move down', onSelect: () => onChange(moveNode(root, node.id, 1)), disabled: index === parent.children.length - 1},
						{label: 'Duplicate', icon: 'copy', onSelect: () => onChange(replaceNode(root, node.id, current => [current, {...cloneNode(current), name: freeName(parent, current.name)}]))},
					]}/>
					<button type="button" className="icon-btn" aria-label={`Remove ${label}`} title="Remove" onClick={() => onChange(replaceNode(root, node.id, () => []))}><Icon name="trash" size={15}/></button>
				</>}
			</div>
			{problem && <small className="payload-problem">{problem}</small>}
			{placeholder && isExpandable(placeholder, values) && (
				<div className="payload-expand">
					<small className="muted">Sends everything inside of <code>{placeholder}</code></small>
					<button type="button" className="btn btn-ghost btn-small" onClick={() => replace(fromJson(expandValue(placeholder, values), node.name))}>Customize its fields</button>
				</div>
			)}
			{isContainer(node) && !collapsed && <Children {...props} values={node.kind === 'repeat' ? itemValues(node.text, values) : values} parent={node} problems={problems}/>}
		</div>
	);
}
