import {Fragment, type ReactNode} from 'react';

/**
 * Renders Markdown (CommonMark with the tables, task lists, strikethrough and autolinks of GitHub) into React elements.
 *
 * The document is never turned into HTML, every node is an element React creates, so a README can not inject markup or script.
 * Raw HTML is not rendered: comments are dropped and tags are removed with their text kept, so centered badges and details blocks stay readable.
 * Only absolute http, https and mailto links become links, they open in a new tab with rel=noopener noreferrer nofollow,
 * relative links would point into the archive of the package and anchors would collide with the hash router of the ui.
 * Images are not loaded, the content security policy blocks other origins and loading them would tell their host who views the package,
 * they are shown as a link to the image instead.
 */
export function Markdown({source}: { source: string }) {
	const lines = stripHtmlComments(source.replace(/\r\n?/g, '\n')).split('\n');
	const references = collectReferences(lines);
	return <div className="markdown">{renderBlocks(parseBlocks(lines), references)}</div>;
}

type Block =
	| { kind: 'heading'; level: number; text: string }
	| { kind: 'paragraph'; text: string }
	| { kind: 'code'; language: string; code: string }
	| { kind: 'quote'; blocks: Block[] }
	| { kind: 'list'; ordered: boolean; start: number; items: { checked: boolean | null; blocks: Block[] }[] }
	| { kind: 'table'; align: ('left' | 'center' | 'right' | null)[]; header: string[]; rows: string[][] }
	| { kind: 'rule' };

const REFERENCE = /^ {0,3}\[([^\]]+)]:\s*<?(\S+?)>?(?:\s+["'(].*["')])?\s*$/;
const LIST_ITEM = /^( {0,3})([-+*]|\d{1,9}[.)])( +|$)(.*)$/;
const FENCE = /^ {0,3}(`{3,}|~{3,})\s*([^`\s]*)/;

function stripHtmlComments(text: string): string {
	return text.replace(/<!--[\s\S]*?-->/g, '');
}

function collectReferences(lines: string[]): Map<string, string> {
	const references = new Map<string, string>();
	for (const line of lines) {
		const match = REFERENCE.exec(line);
		if (match) {
			references.set(match[1].toLowerCase(), match[2]);
		}
	}
	return references;
}

function isBlank(line: string): boolean {
	return line.trim() === '';
}

function isRule(line: string): boolean {
	return /^ {0,3}([-*_])( *\1){2,} *$/.test(line);
}

function isTableSeparator(line: string): boolean {
	return /^ *\|? *:?-+:? *(\| *:?-+:? *)*\|? *$/.test(line) && line.includes('-');
}

function splitRow(line: string): string[] {
	let row = line.trim();
	if (row.startsWith('|')) {
		row = row.substring(1);
	}
	if (row.endsWith('|') && !row.endsWith('\\|')) {
		row = row.substring(0, row.length - 1);
	}
	const cells: string[] = [];
	let current = '';
	let code = false;
	for (let index = 0; index < row.length; index++) {
		const char = row[index];
		if (char === '\\' && row[index + 1] === '|') {
			current += '|';
			index++;
		} else if (char === '`') {
			code = !code;
			current += char;
		} else if (char === '|' && !code) {
			cells.push(current.trim());
			current = '';
		} else {
			current += char;
		}
	}
	cells.push(current.trim());
	return cells;
}

/**
 * Whether a line starts a block that ends a paragraph.
 */
function interrupts(line: string): boolean {
	return /^ {0,3}#{1,6}( |$)/.test(line) || FENCE.test(line) || /^ {0,3}>/.test(line) || isRule(line) || /^ {0,3}([-+*]|1[.)]) +\S/.test(line);
}

function parseBlocks(lines: string[]): Block[] {
	const blocks: Block[] = [];
	let index = 0;
	while (index < lines.length) {
		const line = lines[index];
		if (isBlank(line) || REFERENCE.test(line)) {
			index++;
			continue;
		}
		const fence = FENCE.exec(line);
		if (fence) {
			const indent = line.length - line.trimStart().length;
			const code: string[] = [];
			index++;
			while (index < lines.length && !new RegExp(`^ {0,3}${fence[1][0] === '`' ? '`' : '~'}{${fence[1].length},}\\s*$`).test(lines[index])) {
				code.push(lines[index].substring(Math.min(indent, lines[index].length - lines[index].trimStart().length)));
				index++;
			}
			index++;
			blocks.push({kind: 'code', language: fence[2], code: code.join('\n')});
			continue;
		}
		if (/^( {4}|\t)/.test(line)) {
			const code: string[] = [];
			while (index < lines.length && (/^( {4}|\t)/.test(lines[index]) || (isBlank(lines[index]) && index + 1 < lines.length && /^( {4}|\t)/.test(lines[index + 1])))) {
				code.push(lines[index].replace(/^( {4}|\t)/, ''));
				index++;
			}
			blocks.push({kind: 'code', language: '', code: code.join('\n')});
			continue;
		}
		const heading = /^ {0,3}(#{1,6})(?: +(.*?))?(?: +#+)? *$/.exec(line);
		if (heading) {
			blocks.push({kind: 'heading', level: heading[1].length, text: heading[2] ?? ''});
			index++;
			continue;
		}
		if (isRule(line)) {
			blocks.push({kind: 'rule'});
			index++;
			continue;
		}
		if (/^ {0,3}>/.test(line)) {
			const quoted: string[] = [];
			while (index < lines.length && !isBlank(lines[index]) && (/^ {0,3}>/.test(lines[index]) || !interrupts(lines[index]))) {
				quoted.push(lines[index].replace(/^ {0,3}> ?/, ''));
				index++;
			}
			blocks.push({kind: 'quote', blocks: parseBlocks(quoted)});
			continue;
		}
		const item = LIST_ITEM.exec(line);
		if (item) {
			const ordered = /\d/.test(item[2]);
			const list: Extract<Block, { kind: 'list' }> = {kind: 'list', ordered, start: ordered ? parseInt(item[2], 10) : 1, items: []};
			while (index < lines.length) {
				const current = LIST_ITEM.exec(lines[index]);
				if (!current || /\d/.test(current[2]) !== ordered) {
					break;
				}
				const contentIndent = current[1].length + current[2].length + Math.max(1, Math.min(current[3].length, 4));
				const body: string[] = [current[4]];
				index++;
				while (index < lines.length) {
					const next = lines[index];
					if (isBlank(next)) {
						// A blank line continues the item only if the next line is indented into it
						if (index + 1 < lines.length && lines[index + 1].length - lines[index + 1].trimStart().length >= contentIndent) {
							body.push('');
							index++;
							continue;
						}
						break;
					}
					const indent = next.length - next.trimStart().length;
					if (indent >= contentIndent) {
						body.push(next.substring(contentIndent));
					} else if (LIST_ITEM.test(next) || interrupts(next)) {
						break;
					} else {
						// A lazy continuation line of the paragraph of the item
						body.push(next.trimStart());
					}
					index++;
				}
				let checked: boolean | null = null;
				const task = /^\[([ xX])] +/.exec(body[0]);
				if (task) {
					checked = task[1] !== ' ';
					body[0] = body[0].substring(task[0].length);
				}
				list.items.push({checked, blocks: parseBlocks(body)});
				while (index < lines.length && isBlank(lines[index]) && index + 1 < lines.length && LIST_ITEM.test(lines[index + 1])) {
					index++;
				}
			}
			blocks.push(list);
			continue;
		}
		if (line.includes('|') && index + 1 < lines.length && isTableSeparator(lines[index + 1])) {
			const header = splitRow(line);
			const align = splitRow(lines[index + 1]).map(cell => cell.startsWith(':') && cell.endsWith(':') ? 'center' as const : cell.endsWith(':') ? 'right' as const : cell.startsWith(':') ? 'left' as const : null);
			const rows: string[][] = [];
			index += 2;
			while (index < lines.length && !isBlank(lines[index]) && lines[index].includes('|')) {
				rows.push(splitRow(lines[index]));
				index++;
			}
			blocks.push({kind: 'table', align, header, rows});
			continue;
		}
		const paragraph: string[] = [line];
		index++;
		while (index < lines.length && !isBlank(lines[index])) {
			// An underline of = or - turns the paragraph into a heading, before a line of dashes is taken as a rule
			const setext = /^ {0,3}(=+|-+) *$/.exec(lines[index]);
			if (setext) {
				blocks.push({kind: 'heading', level: setext[1][0] === '=' ? 1 : 2, text: paragraph.join(' ')});
				paragraph.length = 0;
				index++;
				break;
			}
			if (interrupts(lines[index])) {
				break;
			}
			paragraph.push(lines[index]);
			index++;
		}
		if (paragraph.length > 0) {
			blocks.push({kind: 'paragraph', text: paragraph.join('\n')});
		}
	}
	return blocks;
}

function renderBlocks(blocks: Block[], references: Map<string, string>, tight = false): ReactNode[] {
	return blocks.map((block, index) => {
		switch (block.kind) {
			case 'heading': {
				const Tag = `h${block.level}` as 'h1';
				return <Tag key={index}>{renderInline(block.text, references)}</Tag>;
			}
			case 'paragraph':
				return tight ? <Fragment key={index}>{renderInline(block.text, references)}</Fragment> : <p key={index}>{renderInline(block.text, references)}</p>;
			case 'code':
				return <pre key={index} className="markdown-code" data-language={block.language || undefined}><code>{block.code}</code></pre>;
			case 'quote':
				return <blockquote key={index}>{renderBlocks(block.blocks, references)}</blockquote>;
			case 'rule':
				return <hr key={index}/>;
			case 'table':
				return (
					<div key={index} className="markdown-table">
						<table>
							<thead>
							<tr>{block.header.map((cell, column) => <th key={column} style={block.align[column] ? {textAlign: block.align[column]!} : undefined}>{renderInline(cell, references)}</th>)}</tr>
							</thead>
							<tbody>
							{block.rows.map((row, rowIndex) => (
								<tr key={rowIndex}>{block.header.map((_, column) => <td key={column} style={block.align[column] ? {textAlign: block.align[column]!} : undefined}>{renderInline(row[column] ?? '', references)}</td>)}</tr>
							))}
							</tbody>
						</table>
					</div>
				);
			case 'list': {
				// A list without blank lines between its items renders its paragraphs without margins
				const itemsTight = block.items.every(item => item.blocks.filter(child => child.kind === 'paragraph').length <= 1);
				const items = block.items.map((item, itemIndex) => (
					<li key={itemIndex} className={item.checked !== null ? 'task' : undefined}>
						{item.checked !== null && <input type="checkbox" checked={item.checked} disabled readOnly aria-label={item.checked ? 'Done' : 'Open'}/>}
						{renderBlocks(item.blocks, references, itemsTight)}
					</li>
				));
				return block.ordered ? <ol key={index} start={block.start !== 1 ? block.start : undefined}>{items}</ol> : <ul key={index}>{items}</ul>;
			}
		}
		return null;
	});
}

/**
 * Whether a url may become a link: absolute http, https and mailto urls only.
 */
export function safeUrl(url: string): string | null {
	const trimmed = url.trim();
	return /^(https?:\/\/|mailto:)[^\s]+$/i.test(trimmed) ? trimmed : null;
}

function link(url: string, children: ReactNode, key: number, title?: string): ReactNode {
	const safe = safeUrl(url);
	if (!safe) {
		return <span key={key} className="markdown-link-text" title={title}>{children}</span>;
	}
	return <a key={key} href={safe} target="_blank" rel="noopener noreferrer nofollow" title={title ?? safe}>{children}</a>;
}

function image(alt: string, url: string, key: number): ReactNode {
	const safe = safeUrl(url);
	const label = <span className="markdown-image" key={key}>{alt || 'image'}</span>;
	return safe ? <a key={key} href={safe} target="_blank" rel="noopener noreferrer nofollow" className="markdown-image-link" title={`Image: ${safe}`}>{label}</a> : label;
}

/**
 * Finds the end of a bracketed text, nested brackets included, -1 if it is not closed.
 */
function closingBracket(text: string, start: number): number {
	let depth = 0;
	for (let index = start; index < text.length; index++) {
		if (text[index] === '\\') {
			index++;
		} else if (text[index] === '[') {
			depth++;
		} else if (text[index] === ']') {
			depth--;
			if (depth === 0) {
				return index;
			}
		}
	}
	return -1;
}

/**
 * Parses the destination of an inline link at the start, (url "title").
 */
function destination(text: string, start: number): { url: string; title?: string; end: number } | null {
	if (text[start] !== '(') {
		return null;
	}
	const match = /^\(\s*<?([^\s<>()]*(?:\([^\s<>()]*\)[^\s<>()]*)*)>?(?:\s+(?:"([^"]*)"|'([^']*)'))?\s*\)/.exec(text.substring(start));
	return match ? {url: match[1], title: match[2] ?? match[3], end: start + match[0].length} : null;
}

const TAG = /^<\/?[A-Za-z][A-Za-z0-9-]*(?:\s+[^<>]*)?\/?>/;

/**
 * Renders the inline content of a block: code spans, emphasis, strikethrough, links, images, autolinks and line breaks.
 */
function renderInline(text: string, references: Map<string, string>): ReactNode[] {
	const nodes: ReactNode[] = [];
	let plain = '';
	let key = 0;
	const flush = () => {
		if (plain) {
			nodes.push(plain);
			plain = '';
		}
	};
	let index = 0;
	while (index < text.length) {
		const char = text[index];
		const rest = text.substring(index);
		if (char === '\\' && index + 1 < text.length) {
			if (text[index + 1] === '\n') {
				flush();
				nodes.push(<br key={key++}/>);
			} else {
				plain += text[index + 1];
			}
			index += 2;
			continue;
		}
		if (char === '\n') {
			// Two spaces before a line break are a hard break, otherwise it is a space
			if (plain.endsWith('  ')) {
				plain = plain.trimEnd();
				flush();
				nodes.push(<br key={key++}/>);
			} else {
				plain = plain.trimEnd() + ' ';
			}
			index++;
			continue;
		}
		if (char === '`') {
			const ticks = /^`+/.exec(rest)![0];
			const end = text.indexOf(ticks, index + ticks.length);
			if (end > 0) {
				flush();
				const code = text.substring(index + ticks.length, end).replace(/\n/g, ' ');
				nodes.push(<code key={key++}>{code.length > 2 && code.startsWith(' ') && code.endsWith(' ') ? code.slice(1, -1) : code}</code>);
				index = end + ticks.length;
				continue;
			}
			plain += ticks;
			index += ticks.length;
			continue;
		}
		if (char === '<') {
			const autolink = /^<((?:https?:\/\/|mailto:)[^\s<>]+)>/i.exec(rest);
			if (autolink) {
				flush();
				nodes.push(link(autolink[1], autolink[1], key++));
				index += autolink[0].length;
				continue;
			}
			const tag = TAG.exec(rest);
			if (tag) {
				// Raw html is not rendered, the tag is dropped and its text kept
				const br = /^<br\s*\/?>/i.test(tag[0]);
				if (br) {
					flush();
					nodes.push(<br key={key++}/>);
				}
				index += tag[0].length;
				continue;
			}
		}
		if (char === '!' && text[index + 1] === '[') {
			const close = closingBracket(text, index + 1);
			const target = close > 0 ? destination(text, close + 1) : null;
			if (target) {
				flush();
				nodes.push(image(text.substring(index + 2, close), target.url, key++));
				index = target.end;
				continue;
			}
		}
		if (char === '[') {
			const close = closingBracket(text, index);
			if (close > 0) {
				const label = text.substring(index + 1, close);
				const target = destination(text, close + 1);
				const reference = /^\[([^\]]*)]/.exec(text.substring(close + 1));
				const referenced = references.get((reference && reference[1] ? reference[1] : label).toLowerCase());
				if (target || referenced !== undefined) {
					flush();
					nodes.push(link(target ? target.url : referenced!, renderInline(label, references), key++, target?.title));
					index = target ? target.end : close + 1 + (reference ? reference[0].length : 0);
					continue;
				}
			}
		}
		if ((char === '*' || char === '_' || char === '~') && rest.length > 1) {
			const strong = char !== '~' && rest.startsWith(char + char);
			const strike = char === '~' && rest.startsWith('~~');
			const delimiter = strong || strike ? char + char : char;
			// An underscore inside a word (snake_case) is no emphasis
			const intraword = char === '_' && /\w/.test(text[index - 1] ?? '');
			if (char !== '~' || strike) {
				const end = text.indexOf(delimiter, index + delimiter.length);
				const inner = end > 0 ? text.substring(index + delimiter.length, end) : '';
				if (!intraword && end > 0 && inner.trim() === inner && inner.length > 0 && !(char === '_' && /\w/.test(text[end + delimiter.length] ?? ''))) {
					flush();
					const children = renderInline(inner, references);
					nodes.push(strike ? <del key={key++}>{children}</del> : strong ? <strong key={key++}>{children}</strong> : <em key={key++}>{children}</em>);
					index = end + delimiter.length;
					continue;
				}
			}
		}
		if ((char === 'h' || char === 'w') && !/\w/.test(text[index - 1] ?? '')) {
			const bare = /^(https?:\/\/|www\.)[^\s<>]*[^\s<>.,:;"')\]!?]/.exec(rest);
			if (bare) {
				flush();
				const url = bare[0].startsWith('www.') ? `https://${bare[0]}` : bare[0];
				nodes.push(link(url, bare[0], key++));
				index += bare[0].length;
				continue;
			}
		}
		plain += char;
		index++;
	}
	flush();
	return nodes;
}
