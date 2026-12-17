import {Fragment, type ReactNode, useEffect, useState} from 'react';
import {api} from '../api';
import {JobBanner, JobRepositories, JobSection, useJobs} from '../components/jobs';
import {groupSettings, SettingsCard} from '../components/settings';
import {type Crumb, ErrorBox, PageHeader, Spinner} from '../components/ui';
import {useAsync} from '../hooks';
import {href} from '../router';
import {useSession} from '../session';
import {VulnerabilityScanJob} from './Vulnerabilities';
import type {Job, Setting} from '../types';

/** The settings of the jobs, the job sections of the pages edit them, they are left out of the setting groups. */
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
	/** The jobs that live on the page, with their switch, interval and result. */
	sections?: string[];
	/** The jobs the settings belong to that live on another page by the setting group they belong to, shown above the group as a read-only status that links there. */
	jobs?: Record<string, string>;
}

/** The groups shown on the pages of their feature, the backup page edits the backup settings. */
const FEATURE_GROUPS = ['Backup'];

const TOPICS = {
	general: {
		title: 'Settings',
		subtitle: 'Changes apply right away and are recorded in the audit log.',
		sections: ['maintenance'],
	},
	security: {
		title: 'Security',
		subtitle: 'Signing, signature checks and vulnerability scans.',
		crumbs: [{label: 'Settings', href: href('settings')}, {label: 'Security'}],
		groups: ['Signatures', 'Vulnerabilities'],
		sections: ['signatures', 'vulnerabilities'],
	},
	storage: {
		title: 'Storage settings',
		subtitle: 'Quota, migrations, sweeps and the integrity check.',
		crumbs: [{label: 'Storage', href: href('storage')}, {label: 'Settings'}],
		groups: ['Storage', 'Storage integrity'],
		jobs: {'storage-sweep': 'Storage', integrity: 'Storage integrity'},
	},
} satisfies Record<string, SettingsTopic>;

/**
 * The summary of a maintenance run without the kinds it found nothing of, e.g. Removed 2 orphaned blobs and 8 expired sessions.
 */
function removedOnly(summary: string): string {
	const [list, ...rest] = summary.split('. ');
	if (!list.startsWith('Removed ')) {
		return summary;
	}
	const parts = list.substring('Removed '.length).split(/, | and (?=\d|the )/).filter(part => !/(^|\s)0\s/.test(part));
	const removed = parts.length === 0 ? 'Nothing to remove' : `Removed ${parts.length > 1 ? `${parts.slice(0, -1).join(', ')} and ${parts[parts.length - 1]}` : parts[0]}`;
	return [removed, ...rest].join('. ');
}

/** How the jobs that live on a settings page describe themselves. */
const SECTIONS: Record<string, { description?: string; disabledHint?: string; result?: (summary: string) => string }> = {
	maintenance: {
		description: 'Deletes what nothing refers to any more, such as orphaned blobs, old temporary files, expired sessions and audit entries beyond the retention. Keep it on, deleted content otherwise keeps using storage.',
		disabledHint: 'Deleted content keeps using storage.',
		result: removedOnly,
	},
	signatures: {
		description: 'Checks the signatures of repositories with a signature policy again, so that added or removed trusted keys show in the results.',
	},
};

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

/** The summary of the last successful run, passed through the rewrite of the job if it has one. */
function resultOf(job: Job, rewrite?: (summary: string) => string): string | undefined {
	const summary = job.lastRun?.success ? job.lastRun.summary : null;
	return summary ? rewrite ? rewrite(summary) : summary : undefined;
}

function SettingsView({topic}: { topic: SettingsTopic }) {
	const {notify} = useSession();
	const settings = useAsync(() => api.settings(), []);
	const jobs = useJobs();
	const job = (name: string): Job | undefined => jobs.data?.find(candidate => candidate.name === name);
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
					{topic.sections?.map(name => {
						const section = job(name);
						if (section && name === 'vulnerabilities') {
							return <VulnerabilityScanJob key={name} job={section} onChanged={jobs.reload}/>;
						}
						return section && <JobSection key={name} job={section} onChanged={jobs.reload} description={SECTIONS[name]?.description}
													  disabledHint={SECTIONS[name]?.disabledHint} result={resultOf(section, SECTIONS[name]?.result)}/>;
					})}
					{groups.map(([group, entries]) => (
						<Fragment key={group}>
							{Object.entries(topic.jobs ?? {}).filter(([, jobGroup]) => jobGroup === group).map(([name]) => {
								const linked = job(name);
								return linked && <JobBanner key={name} job={linked} link/>;
							})}
							<SettingsCard title={group} settings={entries} onSave={async changes => {
								setCurrent(await api.updateSettings(changes));
								notify('Settings saved');
							}}/>
						</Fragment>
					))}
				</div>
			)}
		</>
	);
}


/** The jobs that delete content of repositories, in the order of the page. */
const CLEANUP_JOBS: { name: string; description: string; empty: string }[] = [
	{name: 'version-retention', description: 'Deletes old package versions by the limits of each repository. The newest version, tagged versions and versions matching a keep pattern stay.', empty: 'No local repository has it switched on'},
	{name: 'oci-untagged-cleanup', description: 'Deletes image manifests no tag points to once they are older than the minimum age, and frees their layers.', empty: 'No local OCI repository has it switched on'},
	{name: 'remote-cache-expiry', description: 'Deletes cached files that were not requested for a while or exceed the cache size, they are fetched again on the next request.', empty: 'No remote repository has it switched on'},
];

/**
 * The jobs that delete content of repositories by the limits each repository sets in its settings, administrators only.
 * The switch here allows a job to run at all, a repository switches it on and starts with a dry run that only reports what would be deleted.
 */
export function RepositoryCleanup() {
	const jobs = useJobs();
	const header = <PageHeader title="Repository cleanup" crumbs={[{label: 'Settings', href: href('settings')}, {label: 'Repository cleanup'}]}
							   subtitle="Each repository sets its limits in its settings and starts with a dry run that only reports what would be deleted."/>;
	if (jobs.error) {
		return (
			<>
				{header}
				<ErrorBox error={jobs.error} onRetry={jobs.reload}/>
			</>
		);
	}
	return (
		<>
			{header}
			{!jobs.data ? <Spinner/> : (
				<div className="stack">
					{CLEANUP_JOBS.map(entry => {
						const job = jobs.data!.find(candidate => candidate.name === entry.name);
						if (!job) {
							return null;
						}
						const dryRuns = job.repositories.filter(repository => repository.dryRun === true).length;
						return (
							<JobSection key={entry.name} job={job} onChanged={jobs.reload} description={entry.description} result={job.repositories.length === 0 ? '' : undefined}
										disabledHint="Its repository settings are hidden until it is switched on." facts={[
								{label: 'Repositories', value: <JobRepositories job={job} empty={entry.empty}/>},
								...(job.repositories.length > 0 ? [{
									label: 'Deletes',
									value: dryRuns === job.repositories.length ? <span className="muted">Nothing, every repository is in a dry run</span>
										: dryRuns === 0 ? 'In every repository' : `In ${job.repositories.length - dryRuns} of ${job.repositories.length} repositories`,
								}] : []),
							]}/>
						);
					})}
				</div>
			)}
		</>
	);
}
