/**
 * Reads entries of zip files (jars, module zips) in the browser to prefill the upload forms, the server reads the archives again and decides.
 * Only the central directory and the selected entry are read, a large archive is not loaded into memory. Zip64 archives are not supported.
 */

const END_OF_CENTRAL_DIRECTORY = 0x06054b50;
const CENTRAL_FILE_HEADER = 0x02014b50;
const LOCAL_FILE_HEADER = 0x04034b50;

interface ZipEntry {
	name: string;
	method: number;
	compressedSize: number;
	size: number;
	offset: number;
}

async function bytes(file: Blob, start: number, end: number): Promise<DataView> {
	return new DataView(await file.slice(start, end).arrayBuffer());
}

async function entries(file: Blob): Promise<ZipEntry[]> {
	// The end of central directory record is at most 64 KiB of comment away from the end
	const tailStart = Math.max(0, file.size - 22 - 65535);
	const tail = await bytes(file, tailStart, file.size);
	let end = -1;
	for (let index = tail.byteLength - 22; index >= 0; index--) {
		if (tail.getUint32(index, true) === END_OF_CENTRAL_DIRECTORY) {
			end = index;
			break;
		}
	}
	if (end < 0) {
		return [];
	}
	const count = tail.getUint16(end + 10, true);
	const size = tail.getUint32(end + 12, true);
	const offset = tail.getUint32(end + 16, true);
	if (offset + size > file.size) {
		return [];
	}
	const directory = await bytes(file, offset, offset + size);
	const decoder = new TextDecoder();
	const result: ZipEntry[] = [];
	let position = 0;
	for (let index = 0; index < count && position + 46 <= directory.byteLength; index++) {
		if (directory.getUint32(position, true) !== CENTRAL_FILE_HEADER) {
			break;
		}
		const nameLength = directory.getUint16(position + 28, true);
		const extraLength = directory.getUint16(position + 30, true);
		const commentLength = directory.getUint16(position + 32, true);
		result.push({
			name: decoder.decode(new Uint8Array(directory.buffer, directory.byteOffset + position + 46, nameLength)),
			method: directory.getUint16(position + 10, true),
			compressedSize: directory.getUint32(position + 20, true),
			size: directory.getUint32(position + 24, true),
			offset: directory.getUint32(position + 42, true),
		});
		position += 46 + nameLength + extraLength + commentLength;
	}
	return result;
}

/**
 * The names of the entries of a zip file, empty if it is not a zip.
 */
export async function zipEntryNames(file: Blob): Promise<string[]> {
	try {
		return (await entries(file)).map(entry => entry.name);
	} catch {
		return [];
	}
}

/**
 * Reads the first entry of a zip file the predicate accepts, null if there is none, it is larger than the limit or can not be decompressed.
 */
export async function readZipEntry(file: Blob, accept: (name: string) => boolean, limit = 1024 * 1024): Promise<{ name: string; text: string } | null> {
	try {
		const entry = (await entries(file)).find(candidate => accept(candidate.name));
		if (!entry || entry.size > limit || entry.compressedSize > limit) {
			return null;
		}
		const header = await bytes(file, entry.offset, entry.offset + 30);
		if (header.getUint32(0, true) !== LOCAL_FILE_HEADER) {
			return null;
		}
		const start = entry.offset + 30 + header.getUint16(26, true) + header.getUint16(28, true);
		const data = file.slice(start, start + entry.compressedSize);
		let content: ArrayBuffer;
		if (entry.method === 0) {
			content = await data.arrayBuffer();
		} else if (entry.method === 8) {
			content = await new Response(data.stream().pipeThrough(new DecompressionStream('deflate-raw'))).arrayBuffer();
		} else {
			return null;
		}
		return {name: entry.name, text: new TextDecoder().decode(content)};
	} catch {
		return null;
	}
}

/**
 * Parses a Java properties file with the key=value lines Maven writes into pom.properties.
 */
export function parseProperties(text: string): Record<string, string> {
	const result: Record<string, string> = {};
	for (const line of text.split(/\r?\n/)) {
		const trimmed = line.trim();
		if (!trimmed || trimmed.startsWith('#') || trimmed.startsWith('!')) {
			continue;
		}
		const match = /^([^=:\s]+)\s*[=:]\s*(.*)$/.exec(trimmed);
		if (match) {
			result[match[1]] = match[2];
		}
	}
	return result;
}

/**
 * Reads the coordinates of a pom, the group and version of the parent apply if the pom has none of its own.
 */
export function parsePom(xml: string): { groupId?: string; artifactId?: string; version?: string; packaging?: string } | null {
	const document = new DOMParser().parseFromString(xml, 'application/xml');
	const project = document.documentElement;
	if (!project || project.localName !== 'project' || document.getElementsByTagName('parsererror').length > 0) {
		return null;
	}
	const child = (parent: Element | null, name: string) => parent ? Array.from(parent.children).find(element => element.localName === name) ?? null : null;
	const text = (parent: Element | null, name: string) => child(parent, name)?.textContent?.trim() || undefined;
	const parent = child(project, 'parent');
	return {
		groupId: text(project, 'groupId') ?? text(parent, 'groupId'),
		artifactId: text(project, 'artifactId'),
		version: text(project, 'version') ?? text(parent, 'version'),
		packaging: text(project, 'packaging'),
	};
}
