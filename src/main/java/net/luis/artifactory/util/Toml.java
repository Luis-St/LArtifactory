package net.luis.artifactory.util;

import org.jspecify.annotations.NonNull;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

/**
 * Parses TOML documents into json objects, used for the {@code Cargo.toml} of crates.<br>
 * <p>
 *     Supports tables, arrays of tables, dotted and quoted keys, basic, literal and multi-line strings, integers, floats, booleans,
 *     arrays and inline tables. Dates and times are kept as strings, nothing of a manifest needs them as dates.
 *     A table that is defined twice is merged instead of rejected, the parser reads manifests and does not validate them.
 * </p>
 */
public final class Toml {

	private final String text;
	private int position;

	private Toml(@NonNull String text) {
		this.text = text;
	}

	/**
	 * Parses a document.<br>
	 *
	 * @throws IllegalArgumentException If the document is not valid TOML
	 */
	@NonNull
	public static ObjectNode parse(@NonNull String text) {
		String content = text.startsWith("﻿") ? text.substring(1) : text;
		return new Toml(content).document();
	}

	private static boolean isBareKey(char c) {
		return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_' || c == '-';
	}

	@NonNull
	private IllegalArgumentException error(@NonNull String message) {
		int line = 1;
		for (int i = 0; i < Math.min(this.position, this.text.length()); i++) {
			if (this.text.charAt(i) == '\n') {
				line++;
			}
		}
		return new IllegalArgumentException(message + " in line " + line);
	}

	private boolean atEnd() {
		return this.position >= this.text.length();
	}

	private char peek() {
		return this.atEnd() ? '\0' : this.text.charAt(this.position);
	}

	private boolean startsWith(@NonNull String prefix) {
		return this.text.startsWith(prefix, this.position);
	}

	private void expect(char c) {
		if (this.peek() != c) {
			throw this.error("Expected '" + c + "'");
		}
		this.position++;
	}

	/**
	 * Skips spaces and tabs.<br>
	 */
	private void skipSpaces() {
		while (!this.atEnd() && (this.peek() == ' ' || this.peek() == '\t')) {
			this.position++;
		}
	}

	private void skipComment() {
		if (this.peek() == '#') {
			while (!this.atEnd() && this.peek() != '\n') {
				this.position++;
			}
		}
	}

	/**
	 * Skips whitespace, line breaks and comments, inside arrays they may appear anywhere.<br>
	 */
	private void skipBlank() {
		while (!this.atEnd()) {
			char c = this.peek();
			if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
				this.position++;
			} else if (c == '#') {
				this.skipComment();
			} else {
				return;
			}
		}
	}

	/**
	 * Requires the end of a line after a key value pair or a table header, only a comment may follow.<br>
	 */
	private void endOfLine() {
		this.skipSpaces();
		this.skipComment();
		if (this.peek() == '\r') {
			this.position++;
		}
		if (!this.atEnd() && this.peek() != '\n') {
			throw this.error("Expected the end of the line");
		}
	}

	@NonNull
	private ObjectNode document() {
		ObjectNode root = Json.object();
		ObjectNode current = root;
		while (true) {
			this.skipBlank();
			if (this.atEnd()) {
				return root;
			}
			if (this.startsWith("[[")) {
				this.position += 2;
				List<String> keys = this.keys();
				this.skipSpaces();
				this.expect(']');
				this.expect(']');
				this.endOfLine();
				ObjectNode parent = this.table(root, keys.subList(0, keys.size() - 1));
				JsonNode existing = parent.get(keys.getLast());
				ArrayNode array;
				if (existing == null) {
					array = parent.putArray(keys.getLast());
				} else if (existing instanceof ArrayNode node) {
					array = node;
				} else {
					throw this.error("Key " + keys.getLast() + " is not an array of tables");
				}
				current = array.addObject();
			} else if (this.peek() == '[') {
				this.position++;
				List<String> keys = this.keys();
				this.skipSpaces();
				this.expect(']');
				this.endOfLine();
				current = this.table(root, keys);
			} else {
				this.keyValue(current);
				this.endOfLine();
			}
		}
	}

	/**
	 * Returns the table at the keys below the parent, creating the missing tables. An array of tables resolves to its last table.<br>
	 */
	@NonNull
	private ObjectNode table(@NonNull ObjectNode parent, @NonNull List<String> keys) {
		ObjectNode current = parent;
		for (String key : keys) {
			JsonNode child = current.get(key);
			if (child == null) {
				current = current.putObject(key);
			} else if (child instanceof ObjectNode object) {
				current = object;
			} else if (child instanceof ArrayNode array && !array.isEmpty() && array.get(array.size() - 1) instanceof ObjectNode last) {
				current = last;
			} else {
				throw this.error("Key " + key + " is not a table");
			}
		}
		return current;
	}

	private void keyValue(@NonNull ObjectNode table) {
		List<String> keys = this.keys();
		this.skipSpaces();
		this.expect('=');
		this.skipSpaces();
		JsonNode value = this.value();
		ObjectNode parent = this.table(table, keys.subList(0, keys.size() - 1));
		parent.set(keys.getLast(), value);
	}

	@NonNull
	private List<String> keys() {
		List<String> keys = new ArrayList<>();
		while (true) {
			this.skipSpaces();
			char c = this.peek();
			if (c == '"') {
				keys.add(this.basicString());
			} else if (c == '\'') {
				keys.add(this.literalString());
			} else {
				int start = this.position;
				while (!this.atEnd() && isBareKey(this.peek())) {
					this.position++;
				}
				if (start == this.position) {
					throw this.error("Expected a key");
				}
				keys.add(this.text.substring(start, this.position));
			}
			this.skipSpaces();
			if (this.peek() != '.') {
				return keys;
			}
			this.position++;
		}
	}

	@NonNull
	private JsonNode value() {
		char c = this.peek();
		if (this.startsWith("\"\"\"")) {
			return Json.MAPPER.getNodeFactory().stringNode(this.multiLineBasicString());
		}
		if (this.startsWith("'''")) {
			return Json.MAPPER.getNodeFactory().stringNode(this.multiLineLiteralString());
		}
		if (c == '"') {
			return Json.MAPPER.getNodeFactory().stringNode(this.basicString());
		}
		if (c == '\'') {
			return Json.MAPPER.getNodeFactory().stringNode(this.literalString());
		}
		if (c == '[') {
			return this.array();
		}
		if (c == '{') {
			return this.inlineTable();
		}
		if (this.startsWith("true")) {
			this.position += 4;
			return Json.MAPPER.getNodeFactory().booleanNode(true);
		}
		if (this.startsWith("false")) {
			this.position += 5;
			return Json.MAPPER.getNodeFactory().booleanNode(false);
		}
		return this.scalar();
	}

	/**
	 * Reads a number, a date or a time, which end at the next delimiter.<br>
	 */
	@NonNull
	private JsonNode scalar() {
		int start = this.position;
		while (!this.atEnd()) {
			char c = this.peek();
			if (c == ',' || c == ']' || c == '}' || c == '#' || c == '\n' || c == '\r') {
				break;
			}
			// A space separates a date from a time, otherwise it ends the value
			if ((c == ' ' || c == '\t') && !(this.position + 1 < this.text.length() && Character.isDigit(this.text.charAt(this.position + 1)) && this.text.substring(start, this.position).matches("\\d{4}-\\d{2}-\\d{2}"))) {
				break;
			}
			this.position++;
		}
		String raw = this.text.substring(start, this.position).strip();
		if (raw.isEmpty()) {
			throw this.error("Expected a value");
		}
		String number = raw.replace("_", "");
		try {
			if (number.startsWith("0x")) {
				return Json.MAPPER.getNodeFactory().numberNode(Long.parseLong(number.substring(2), 16));
			}
			if (number.startsWith("0o")) {
				return Json.MAPPER.getNodeFactory().numberNode(Long.parseLong(number.substring(2), 8));
			}
			if (number.startsWith("0b")) {
				return Json.MAPPER.getNodeFactory().numberNode(Long.parseLong(number.substring(2), 2));
			}
			if (number.matches("[+-]?\\d+")) {
				return Json.MAPPER.getNodeFactory().numberNode(Long.parseLong(number));
			}
			if (number.matches("[+-]?\\d+(\\.\\d+)?([eE][+-]?\\d+)?")) {
				return Json.MAPPER.getNodeFactory().numberNode(Double.parseDouble(number));
			}
		} catch (NumberFormatException e) {
			throw this.error("Invalid number " + raw);
		}
		if (raw.matches("[+-]?(inf|nan)") || raw.matches("[0-9:.TZtz+ -]+")) {
			return Json.MAPPER.getNodeFactory().stringNode(raw);
		}
		throw this.error("Invalid value " + raw);
	}

	@NonNull
	private ArrayNode array() {
		this.expect('[');
		ArrayNode array = Json.array();
		while (true) {
			this.skipBlank();
			if (this.peek() == ']') {
				this.position++;
				return array;
			}
			array.add(this.value());
			this.skipBlank();
			if (this.peek() == ',') {
				this.position++;
			} else if (this.peek() != ']') {
				throw this.error("Expected ',' or ']'");
			}
		}
	}

	@NonNull
	private ObjectNode inlineTable() {
		this.expect('{');
		ObjectNode table = Json.object();
		this.skipSpaces();
		if (this.peek() == '}') {
			this.position++;
			return table;
		}
		while (true) {
			this.skipBlank();
			this.keyValue(table);
			this.skipBlank();
			if (this.peek() == ',') {
				this.position++;
			} else if (this.peek() == '}') {
				this.position++;
				return table;
			} else {
				throw this.error("Expected ',' or '}'");
			}
		}
	}

	@NonNull
	private String basicString() {
		this.expect('"');
		StringBuilder result = new StringBuilder();
		while (true) {
			if (this.atEnd() || this.peek() == '\n') {
				throw this.error("Unterminated string");
			}
			char c = this.text.charAt(this.position++);
			if (c == '"') {
				return result.toString();
			}
			if (c == '\\') {
				this.escape(result);
			} else {
				result.append(c);
			}
		}
	}

	private void escape(@NonNull StringBuilder result) {
		if (this.atEnd()) {
			throw this.error("Unterminated escape");
		}
		char c = this.text.charAt(this.position++);
		switch (c) {
			case 'b' -> result.append('\b');
			case 't' -> result.append('\t');
			case 'n' -> result.append('\n');
			case 'f' -> result.append('\f');
			case 'r' -> result.append('\r');
			case 'e' -> result.append('\u001b');
			case '"' -> result.append('"');
			case '\\' -> result.append('\\');
			case 'u', 'U' -> {
				int length = c == 'u' ? 4 : 8;
				if (this.position + length > this.text.length()) {
					throw this.error("Invalid unicode escape");
				}
				try {
					result.appendCodePoint(Integer.parseInt(this.text.substring(this.position, this.position + length), 16));
				} catch (IllegalArgumentException e) {
					throw this.error("Invalid unicode escape");
				}
				this.position += length;
			}
			default -> throw this.error("Invalid escape \\" + c);
		}
	}

	@NonNull
	private String literalString() {
		this.expect('\'');
		int end = this.text.indexOf('\'', this.position);
		int newline = this.text.indexOf('\n', this.position);
		if (end < 0 || (newline >= 0 && newline < end)) {
			throw this.error("Unterminated string");
		}
		String value = this.text.substring(this.position, end);
		this.position = end + 1;
		return value;
	}

	@NonNull
	private String multiLineBasicString() {
		this.position += 3;
		this.skipFirstNewline();
		StringBuilder result = new StringBuilder();
		while (true) {
			if (this.atEnd()) {
				throw this.error("Unterminated string");
			}
			if (this.startsWith("\"\"\"")) {
				// Up to two quotes directly before the closing delimiter belong to the string
				int quotes = 3;
				while (quotes < 5 && this.position + quotes < this.text.length() && this.text.charAt(this.position + quotes) == '"') {
					quotes++;
				}
				result.append("\"".repeat(quotes - 3));
				this.position += quotes;
				return result.toString();
			}
			char c = this.text.charAt(this.position++);
			if (c != '\\') {
				result.append(c);
				continue;
			}
			// A backslash at the end of a line trims the line break and the whitespace that follows
			int lookahead = this.position;
			while (lookahead < this.text.length() && (this.text.charAt(lookahead) == ' ' || this.text.charAt(lookahead) == '\t')) {
				lookahead++;
			}
			if (lookahead < this.text.length() && (this.text.charAt(lookahead) == '\n' || this.text.charAt(lookahead) == '\r')) {
				this.position = lookahead;
				while (!this.atEnd() && Character.isWhitespace(this.peek())) {
					this.position++;
				}
			} else {
				this.escape(result);
			}
		}
	}

	@NonNull
	private String multiLineLiteralString() {
		this.position += 3;
		this.skipFirstNewline();
		int end = this.text.indexOf("'''", this.position);
		if (end < 0) {
			throw this.error("Unterminated string");
		}
		// Up to two quotes directly before the closing delimiter belong to the string
		for (int quotes = 0; quotes < 2 && end + 3 < this.text.length() && this.text.charAt(end + 3) == '\''; quotes++) {
			end++;
		}
		String value = this.text.substring(this.position, end);
		this.position = end + 3;
		return value;
	}

	private void skipFirstNewline() {
		if (this.startsWith("\r\n")) {
			this.position += 2;
		} else if (this.peek() == '\n') {
			this.position++;
		}
	}
}
