import {type ReactNode, useEffect, useState} from 'react';
import {api} from '../api';
import {JobStatus} from '../components/jobs';
import {groupSettings, SettingsCard} from '../components/settings';
import {type Crumb, ErrorBox, PageHeader, Spinner} from '../components/ui';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import type {Setting} from '../types';

/** The settings of the jobs, the page of the scheduled jobs edits them, they are left out of the setting groups. */
const JOB_GROUP = 'Jobs';

/**
 * A page of settings about one topic, the groups it shows are picked by name.
 */
interface SettingsTopic {
	title: string;
	subtitle: ReactNode;
	crumbs?: Crumb[];
	/** The setting groups shown, undefined for every group no topic page and no feature page shows. */
	groups?: string[];
	/** The jobs the settings belong to, shown as a read-only status that links to the page of the scheduled jobs. */
	jobs?: string[];
}

/** The groups shown on the pages of their feature, the backup page edits the backup settings. */
const FEATURE_GROUPS = ['Backup'];

const TOPICS = {
	general: {
		title: 'Settings',
		subtitle: 'Changes apply right away and are recorded in the audit log.',
	},
	security: {
		title: 'Security',
		subtitle: 'Signing, signature checks and vulnerability scans.',
		crumbs: [{label: 'Settings', href: href('settings')}, {label: 'Security'}],
		groups: ['Signatures', 'Vulnerabilities'],
		jobs: ['signatures', 'vulnerabilities'],
	},
	storage: {
		title: 'Storage settings',
		subtitle: 'Quota, migrations, sweeps and the integrity check.',
		crumbs: [{label: 'Storage', href: href('storage')}, {label: 'Settings'}],
		groups: ['Storage', 'Storage integrity'],
		jobs: ['storage-sweep', 'integrity'],
	},
} satisfies Record<string, SettingsTopic>;

const TOPIC_LIST: SettingsTopic[] = Object.values(TOPICS);
const CLAIMED_GROUPS = new Set([JOB_GROUP, ...FEATURE_GROUPS, ...TOPIC_LIST.flatMap(topic => topic.groups ?? [])]);

/**
 * The general runtime settings of the instance, administrators only.
 */
export function Settings() {
	return <SettingsView topic={TOPICS.general}/>;
}

/**
 * The settings of signatures and vulnerability scans, administrators only.
 */
export function SecuritySettings() {
	return <SettingsView topic={TOPICS.security}/>;
}

/**
 * The settings of the storage locations, migrations, sweeps and the integrity check, administrators only.
 */
export function StorageSettings() {
	return <SettingsView topic={TOPICS.storage}/>;
}

function SettingsView({topic}: { topic: SettingsTopic }) {
	const {notify} = useSession();
	const settings = useAsync(() => api.settings(), []);
	const [current, setCurrent] = useState<Setting[]>();
	useEffect(() => setCurrent(settings.data), [settings.data]);
	const header = <PageHeader title={topic.title} subtitle={topic.subtitle} crumbs={topic.crumbs}/>;

	if (settings.error) {
		return (
			<>
				{header}
				<ErrorBox error={settings.error} onRetry={settings.reload}/>
			</>
		);
	}
	const shown = (current ?? []).filter(setting => topic.groups ? topic.groups.includes(setting.group) : !CLAIMED_GROUPS.has(setting.group));
	// The groups keep the order of the topic, a group the server lists in another place would otherwise jump around
	const groups = groupSettings(shown).sort(([a], [b]) => (topic.groups?.indexOf(a) ?? 0) - (topic.groups?.indexOf(b) ?? 0));

	return (
		<>
			{header}
			{!current ? <Spinner/> : (
				<div className="stack">
					{topic.jobs?.map(name => <JobStatus key={name} name={name}/>)}
					{groups.map(([group, entries]) => (
						<SettingsCard key={group} title={group} settings={entries} onSave={async changes => {
							setCurrent(await api.updateSettings(changes));
							notify('Settings saved');
						}}/>
					))}
				</div>
			)}
		</>
	);
}

