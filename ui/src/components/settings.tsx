import {type FormEvent, type ReactNode, useEffect, useState} from 'react';
import {formatBytes} from '../format';
import type {Setting, SettingValue} from '../types';
import {Select} from './Select';
import {Button, Card, ErrorBox, errorText, Field, Toggle} from './ui';

const BYTE_UNITS = [
	{id: 'B', factor: 1},
	{id: 'KB', factor: 1024},
	{id: 'MB', factor: 1024 ** 2},
	{id: 'GB', factor: 1024 ** 3},
	{id: 'TB', factor: 1024 ** 4},
] as const;
type ByteUnit = (typeof BYTE_UNITS)[number]['id'];

/** The largest unit a size is a whole multiple of, so a stored quota is shown as it was entered. */
function byteUnit(bytes: number): ByteUnit {
	return [...BYTE_UNITS].reverse().find(unit => bytes >= unit.factor && bytes % unit.factor === 0)?.id ?? 'B';
}

function factorOf(unit: ByteUnit): number {
	return BYTE_UNITS.find(entry => entry.id === unit)!.factor;
}

/** The value a setting has while it is unset, shown as the placeholder of an empty field. */
function defaultText(setting: Setting): string {
	if (setting.defaultValue === null) {
		return setting.unit === 'bytes' ? 'No limit' : 'Not set';
	}
	return setting.unit === 'bytes' && typeof setting.defaultValue === 'number' ? formatBytes(setting.defaultValue) : String(setting.defaultValue);
}

/**
 * The control of one setting, chosen by its type. An empty number or text field stands for null, which resets the setting to its default.
 */
export function SettingInput({setting, value, onChange}: { setting: Setting; value: SettingValue; onChange: (value: SettingValue) => void }) {
	const [unit, setUnit] = useState<ByteUnit>(() => (typeof value === 'number' ? byteUnit(value) : 'GB'));
	const [text, setText] = useState(() => (typeof value === 'number' && setting.unit === 'bytes' ? String(value / factorOf(unit)) : value === null ? '' : String(value)));
	// The description is kept in a tooltip, a settings page with a paragraph below every field is hard to scan
	const help = <>{setting.description}{setting.changed && setting.updatedBy ? ` Changed by ${setting.updatedBy}.` : ''}</>;
	
	// A value replaced from outside (saved or reset) is shown again, typing keeps the text as it is entered
	useEffect(() => {
		if (setting.type === 'number' && setting.unit === 'bytes') {
			const nextUnit = typeof value === 'number' ? byteUnit(value) : unit;
			setUnit(nextUnit);
			setText(typeof value === 'number' ? String(value / factorOf(nextUnit)) : '');
		} else if (setting.type !== 'boolean') {
			setText(value === null ? '' : String(value));
		}
	}, [setting.updatedAt, setting.key]);
	
	const changeNumber = (raw: string, factor: number) => {
		setText(raw);
		const parsed = Number(raw);
		onChange(raw.trim() === '' ? null : Number.isFinite(parsed) ? Math.round(parsed * factor) : NaN);
	};
	
	switch (setting.type) {
		case 'boolean':
			return <Toggle checked={value === true} onChange={onChange} label={setting.label} help={help}/>;
		case 'choice':
			return (
				<Field label={setting.label} help={help}>
					<Select label={setting.label} value={String(value ?? setting.defaultValue ?? '')} onChange={onChange}
							options={(setting.choices ?? []).map(choice => ({value: choice, label: choice}))}/>
				</Field>
			);
		case 'text':
			return (
				<Field label={setting.label} help={help}>
					<input value={text} maxLength={setting.maxLength ?? undefined} placeholder={defaultText(setting)} onChange={event => {
						setText(event.target.value);
						onChange(event.target.value.trim() === '' ? null : event.target.value);
					}}/>
				</Field>
			);
		case 'number':
			if (setting.unit === 'bytes') {
				return (
					<Field label={setting.label} help={help}>
						<div className="inline-form setting-inline">
							<input type="number" min={0} step="any" value={text} placeholder={defaultText(setting)} className="input-number" onChange={event => changeNumber(event.target.value, factorOf(unit))}/>
							<Select<ByteUnit> label={`Unit of ${setting.label}`} value={unit} options={BYTE_UNITS.map(entry => ({value: entry.id, label: entry.id}))} onChange={next => {
								setUnit(next);
								if (text.trim() !== '') {
									onChange(Math.round(Number(text) * factorOf(next)));
								}
							}}/>
						</div>
					</Field>
				);
			}
			return (
				<Field label={setting.label} help={help}>
					<div className="inline-form setting-inline">
						<input type="number" step={1} min={setting.min ?? undefined} max={setting.max ?? undefined} value={text} placeholder={defaultText(setting)} className="input-number"
							   onChange={event => changeNumber(event.target.value, 1)}/>
						{setting.unit && <span className="muted">{setting.unit}</span>}
					</div>
				</Field>
			);
	}
}

/** The current values of settings by key. */
export function settingValues(settings: Setting[]): Record<string, SettingValue> {
	return Object.fromEntries(settings.map(setting => [setting.key, setting.value]));
}

/** Checks a value in the ui first, the server validates it again. */
function invalid(setting: Setting, value: SettingValue): string | undefined {
	if (setting.type !== 'number' || value === null) {
		return undefined;
	}
	if (typeof value !== 'number' || !Number.isInteger(value)) {
		return `${setting.label} must be a whole number`;
	}
	if ((setting.min !== null && value < setting.min) || (setting.max !== null && value > setting.max)) {
		return setting.unit === 'bytes' ? `${setting.label} must be at least ${formatBytes(setting.min ?? 0)}` : `${setting.label} must be between ${setting.min} and ${setting.max}`;
	}
	return undefined;
}

/**
 * A card with the settings of one group and a save button, only the changed values are sent.
 */
export function SettingsCard({title, settings, onSave, children, inputs}: {
	title: ReactNode;
	settings: Setting[];
	onSave: (changes: Record<string, SettingValue>) => Promise<void>;
	children?: ReactNode;
	/** Controls that replace the default control of a setting by its key, e.g. a list of repositories instead of a text field. */
	inputs?: Record<string, (value: SettingValue, onChange: (value: SettingValue) => void) => ReactNode>;
}) {
	const [values, setValues] = useState(() => settingValues(settings));
	const [busy, setBusy] = useState(false);
	const [error, setError] = useState<string>();
	// Only a changed stored value replaces the edited values, a re-render of the parent keeps what was typed
	const stored = settings.map(setting => `${setting.key}=${JSON.stringify(setting.value)}`).join('\n');
	useEffect(() => setValues(settingValues(settings)), [stored]);
	const changes = Object.fromEntries(settings.filter(setting => values[setting.key] !== setting.value).map(setting => [setting.key, values[setting.key]]));
	const dirty = Object.keys(changes).length > 0;
	
	const save = async (event: FormEvent) => {
		event.preventDefault();
		const problem = settings.map(setting => invalid(setting, values[setting.key])).find(Boolean);
		if (problem) {
			setError(problem);
			return;
		}
		setBusy(true);
		setError(undefined);
		try {
			await onSave(changes);
		} catch (e) {
			setError(errorText(e));
		} finally {
			setBusy(false);
		}
	};
	
	return (
		<Card title={title}>
			<form className="form" onSubmit={save}>
				{children}
				{settings.map(setting => {
					const change = (value: SettingValue) => setValues(current => ({...current, [setting.key]: value}));
					const custom = inputs?.[setting.key];
					return custom ? <div key={setting.key}>{custom(values[setting.key] ?? null, change)}</div>
						: <SettingInput key={setting.key} setting={setting} value={values[setting.key] ?? null} onChange={change}/>;
				})}
				{error && <ErrorBox error={error}/>}
				<div><Button variant="primary" type="submit" disabled={busy || !dirty}>{busy ? 'Saving…' : 'Save changes'}</Button></div>
			</form>
		</Card>
	);
}

/** Groups settings by their group in the order the server lists them. */
export function groupSettings(settings: Setting[]): [string, Setting[]][] {
	const groups = new Map<string, Setting[]>();
	for (const setting of settings) {
		groups.set(setting.group, [...(groups.get(setting.group) ?? []), setting]);
	}
	return [...groups.entries()];
}

/**
 * The used storage of a repository against its quota.
 */
export function QuotaMeter({used, max}: { used: number | undefined; max: number | null }) {
	if (used === undefined) {
		return <span className="muted small">…</span>;
	}
	if (max === null) {
		return <span className="small"><strong>{formatBytes(used)}</strong> <span className="muted">used, no quota</span></span>;
	}
	const share = max > 0 ? Math.min(100, (used / max) * 100) : 100;
	const tone = share >= 95 ? 'var(--danger)' : share >= 80 ? 'var(--warning)' : 'var(--accent)';
	return (
		<div className="quota">
			<div className="small"><strong>{formatBytes(used)}</strong> <span className="muted">of {formatBytes(max)} used ({Math.round(share)} %)</span></div>
			<div className="meter" role="meter" aria-valuemin={0} aria-valuemax={100} aria-valuenow={Math.round(share)} aria-label="Storage quota used" title={`${formatBytes(used)} of ${formatBytes(max)}`}>
				<span style={{width: `${share}%`, background: tone}}/>
			</div>
		</div>
	);
}
