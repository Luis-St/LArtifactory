import {useEffect, useRef, useState} from 'react';
import type {WebhookEventInfo, WebhookEventValue} from '../types';
import {
	cloneNode, createNode, draftProblem, eventDescription, eventLabel, findNode, freeName, fromJson, isContainer, type Json, moveNode, type NodeKind, nodeProblems, parseRaw, type PayloadDraft, type PayloadDrafts, presets,
	preview, replaceNode, standardTemplate, type TemplateNode, toJson, updateNode, valuePaths,
} from '../webhookTemplate';
import {Icon} from './icons';
import {Select} from './Select';
import {CodeBlock, Menu, Segmented} from './ui';

const KINDS: { value: NodeKind; label: string }[] = [
	{value: 'text', label: 'Text'},
	{value: 'number', label: 'Number'},
	{value: 'boolean', label: 'Boolean'},
	{value: 'null', label: 'Null'},
	{value: 'object', label: 'Object'},
	{value: 'list', label: 'List'},
];

type TextControl = HTMLInputElement | HTMLTextAreaElement;

/**
 * The page of one event: the standard body, or a custom one that is edited as a tree or as json, with the values of the event and a preview next to it.
 */
export function PayloadPage({info, draft, drafts, onChange}: { info: WebhookEventInfo; draft: PayloadDraft | undefined; drafts: PayloadDrafts; onChange: (draft: PayloadDraft) => void }) {
	// The value a click in the list of values inserts into, a text of the tree (its id) or the json editor
	const [selected, setSelected] = useState<number | 'raw' | null>(null);
	const control = useRef<TextControl | null>(null);
	const caret = useRef<number | null>(null);
	const custom = draft?.custom ?? false;
	const root = draft?.root;
	const raw = draft?.raw ?? null;
	const problem = draftProblem(draft, info.values);
	const rawError = raw === null ? undefined : (parsed => 'error' in parsed ? parsed.error : undefined)(parseRaw(raw));
	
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
	const setMode = (mode: 'standard' | 'builder' | 'json') => {
		setSelected(null);
		const current = root ?? fromJson(standardTemplate(info.values));
		if (mode === 'standard') {
			onChange({custom: false, root: current, raw: null});
		} else {
			onChange({custom: true, root: current, raw: mode === 'json' ? raw ?? JSON.stringify(toJson(current), null, 2) : null});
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
			setRoot({...root, children: [...root.children, createNode('text', freeName(root, name), placeholder)]});
		}
	};
	const select = (id: number | 'raw', element: TextControl) => {
		control.current = element;
		setSelected(id);
	};
	
	const others = Object.entries(drafts).filter(([event, other]) => event !== info.event && other.custom);
	const mode = !custom ? 'standard' : raw === null ? 'builder' : 'json';
	const template: Json = custom && root ? toJson(root) : standardTemplate(info.values);
	return (
		<div className="payload-page">
			<div className="payload-toolbar">
				<div>
					<h3>{eventLabel(info.event)}</h3>
					<small className="muted">{eventDescription(info.event)}</small>
				</div>
				<Segmented label="Request body" value={mode} onChange={next => {
					// The builder can not show json that is not valid, leaving the editor would lose the text
					if (!(rawError && next === 'builder')) {
						setMode(next);
					}
				}} options={[{id: 'standard', label: 'Standard'}, {id: 'builder', label: 'Builder'}, {id: 'json', label: 'JSON'}]}/>
				{custom && (
					<Menu label="Start from" trigger={<span className="btn btn-secondary btn-small">Start from<Icon name="chevron-down" size={14}/></span>} items={[
						...presets(info).map(preset => ({label: preset.label, onSelect: () => start(preset.template)})),
						...others.map(([event, other]) => ({label: `Copy of ${eventLabel(event)}`, onSelect: () => start(toJson(other.root))})),
					]}/>
				)}
			</div>
			<div className="payload-columns">
				<div className="payload-editor">
					{!custom && (
						<>
							<button type="button" className="builder-card builder-card-active" aria-pressed="true">
								<Icon name="check" size={16}/>
								<span><strong>Standard body</strong><small className="muted">The body of LArtifactory as shown in the preview, nothing to configure</small></span>
							</button>
							<h4 className="builder-heading">Or build your own body, starting from</h4>
							<div className="builder-cards">
								{/* A body that was switched off is still there and can be continued */}
								{root && <PresetCard label="Your last body" description="Continue with the body you switched off" onSelect={() => setMode('builder')}/>}
								{presets(info).map(preset => <PresetCard key={preset.label} label={preset.label} description={preset.description} onSelect={() => start(preset.template)}/>)}
								{others.map(([event, other]) => <PresetCard key={event} label={`Copy of ${eventLabel(event)}`} description="The body you built for that event" onSelect={() => start(toJson(other.root))}/>)}
							</div>
						</>
					)}
					{custom && raw === null && root && <Tree root={root} values={info.values} selected={selected} onSelect={select} onChange={setRoot}/>}
					{raw !== null && custom && (
						<>
							<textarea className="payload-raw" spellCheck={false} aria-label="Body as JSON" value={raw} onChange={event => setRaw(event.target.value)} onFocus={event => select('raw', event.target)}/>
							{problem && <small className="payload-problem">{problem}</small>}
						</>
					)}
				</div>
				<div className="payload-side">
					{custom && <Values values={info.values} hint={selected === null ? 'Click to add a field, or select a text first to insert it there' : 'Click to insert at the cursor'} onInsert={insert}/>}
					<CodeBlock title="Preview with sample values" code={rawError ? 'The JSON is not valid' : preview(template, info.values)}/>
				</div>
			</div>
		</div>
	);
}

function PresetCard({label, description, onSelect}: { label: string; description: string; onSelect: () => void }) {
	return (
		<button type="button" className="builder-card" onClick={onSelect}>
			<Icon name="plus" size={16}/>
			<span><strong>{label}</strong><small className="muted">{description}</small></span>
		</button>
	);
}

/**
 * The values of the event, those inside of an object or a list are listed below it once it is expanded.
 */
function Values({values, hint, onInsert}: { values: WebhookEventValue[]; hint: string; onInsert: (path: string) => void }) {
	const [open, setOpen] = useState<string | null>(null);
	const sampleText = (sample: Json) => sample === null ? 'null' : typeof sample === 'string' ? sample : JSON.stringify(sample);
	return (
		<div className="payload-values">
			<div className="payload-values-header"><strong>Values</strong><small className="muted">{hint}</small></div>
			<div className="payload-values-list">
				{values.map(value => {
					const [own, ...inner] = valuePaths(value);
					return (
						<div key={value.name}>
							<div className="payload-value-row">
								{/* The text that is edited keeps the focus and with it the position of the cursor */}
								<button type="button" className="payload-value" title={value.description} onMouseDown={event => event.preventDefault()} onClick={() => onInsert(value.name)}>
									<code>{value.name}</code>
									<span className="faint">{sampleText(own.sample)}</span>
								</button>
								{inner.length > 0 && (
									<button type="button" className="icon-btn" aria-expanded={open === value.name} aria-label={`Values inside of ${value.name}`} title="Values inside" onMouseDown={event => event.preventDefault()}
											onClick={() => setOpen(current => current === value.name ? null : value.name)}><Icon name="chevron-down" size={14}/></button>
								)}
							</div>
							{open === value.name && inner.map(entry => (
								<button key={entry.path} type="button" className="payload-value payload-value-inner" onMouseDown={event => event.preventDefault()} onClick={() => onInsert(entry.path)}>
									<code>{entry.path.slice(value.name.length + 1)}</code>
									<span className="faint">{sampleText(entry.sample)}</span>
								</button>
							))}
						</div>
					);
				})}
			</div>
		</div>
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

function Children({parent, problems, ...props}: TreeProps & { parent: TemplateNode; problems: Map<number, string> }) {
	const {root, onChange} = props;
	const add = (kind: NodeKind) => onChange(updateNode(root, parent.id, node => ({...node, children: [...node.children, createNode(kind)]})));
	return (
		<div className="payload-children">
			{parent.children.map((child, index) => <Row key={child.id} {...props} parent={parent} node={child} index={index} problems={problems}/>)}
			<div className="payload-add">
				<button type="button" className="btn btn-ghost btn-small" onClick={() => add('text')}><Icon name="plus" size={14}/>{parent.kind === 'list' ? 'Entry' : 'Field'}</button>
				<button type="button" className="btn btn-ghost btn-small" onClick={() => add('object')}><Icon name="plus" size={14}/>Object</button>
				<button type="button" className="btn btn-ghost btn-small" onClick={() => add('list')}><Icon name="plus" size={14}/>List</button>
			</div>
		</div>
	);
}

function Row({parent, node, index, problems, ...props}: TreeProps & { parent: TemplateNode; node: TemplateNode; index: number; problems: Map<number, string> }) {
	const {root, selected, onSelect, onChange} = props;
	const [collapsed, setCollapsed] = useState(false);
	const problem = problems.get(node.id);
	const label = parent.kind === 'list' ? `entry ${index + 1}` : node.name || 'the field';
	const change = (next: Partial<TemplateNode>) => onChange(updateNode(root, node.id, current => ({...current, ...next})));
	const setKind = (kind: NodeKind) => change({
		kind,
		// A value that is turned into an object or a list goes into it instead of being lost
		children: (kind === 'object' || kind === 'list') && node.kind === 'text' && node.text && node.children.length === 0 ? [createNode('text', 'value', node.text)] : node.children,
	});
	return (
		<div className="payload-node">
			<div className={`payload-row${selected === node.id ? ' payload-row-selected' : ''}`}>
				{isContainer(node)
					? <button type="button" className="icon-btn payload-collapse" aria-expanded={!collapsed} aria-label={`${collapsed ? 'Expand' : 'Collapse'} ${label}`} onClick={() => setCollapsed(!collapsed)}><Icon name="chevron-down" size={14}/></button>
					: <span/>}
				{parent.kind === 'list'
					? <span className="payload-index faint">{index + 1}</span>
					: <input className="payload-name" value={node.name} onChange={event => change({name: event.target.value})} aria-label="Field name" placeholder="name" autoFocus={!node.name}/>}
				<Select label={`Type of ${label}`} value={node.kind} onChange={setKind} options={KINDS}/>
				<div className="payload-content">
					{node.kind === 'text' && <textarea rows={node.text.split('\n').length} value={node.text} onChange={event => change({text: event.target.value})} onFocus={event => onSelect(node.id, event.target)}
													   aria-label={`Value of ${label}`} placeholder="Text and {{values}}"/>}
					{node.kind === 'number' && <input value={node.text} inputMode="decimal" onChange={event => change({text: event.target.value})} aria-label={`Value of ${label}`} placeholder="0"/>}
					{node.kind === 'boolean' && <Segmented label={`Value of ${label}`} value={node.checked ? 'true' : 'false'} onChange={value => change({checked: value === 'true'})} options={[{id: 'true', label: 'true'}, {id: 'false', label: 'false'}]}/>}
					{node.kind === 'null' && <span className="faint">null</span>}
					{isContainer(node) && <span className="faint small">{node.children.length} {node.kind === 'list' ? (node.children.length === 1 ? 'entry' : 'entries') : (node.children.length === 1 ? 'field' : 'fields')}</span>}
				</div>
				<Menu label={`Actions of ${label}`} items={[
					{label: 'Move up', onSelect: () => onChange(moveNode(root, node.id, -1)), disabled: index === 0},
					{label: 'Move down', onSelect: () => onChange(moveNode(root, node.id, 1)), disabled: index === parent.children.length - 1},
					{label: 'Duplicate', icon: 'copy', onSelect: () => onChange(replaceNode(root, node.id, current => [current, {...cloneNode(current), name: freeName(parent, current.name)}]))},
				]}/>
				<button type="button" className="icon-btn" aria-label={`Remove ${label}`} title="Remove" onClick={() => onChange(replaceNode(root, node.id, () => []))}><Icon name="trash" size={15}/></button>
			</div>
			{problem && <small className="payload-problem">{problem}</small>}
			{isContainer(node) && !collapsed && <Children {...props} parent={node} problems={problems}/>}
		</div>
	);
}
