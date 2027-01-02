package net.luis.artifactory.repository;

import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.dto.WebhookPayload;
import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.luis.artifactory.repository.WebhookService.*;

/**
 * The request bodies of webhooks: the standard payload every event has, and the custom payloads a webhook can define per event type.<br>
 * <p>
 *     A custom payload is a json object or list whose texts can have placeholders. A dot reaches into a value, {@code {{vulnerabilities.0.id}}}.
 *     An object with {@code $each} and {@code $item} repeats the item for every entry of a list, the entry is the value {@code item} inside of it.
 *     The payloads are stored as a json object that maps the event type to its template, and the paths as one that maps it to its path.
 * </p>
 */
public final class WebhookPayloads {
	
	public static final int MAX_TEMPLATE_LENGTH = 65_536;
	public static final int MAX_DEPTH = 20;
	public static final int MAX_PATH_LENGTH = 512;
	/** The entries all repeated lists of one payload can have together, nested lists would otherwise multiply without a limit. */
	public static final int MAX_REPEATED = 10_000;
	
	private static final String EACH = "$each";
	private static final String ITEM = "$item";
	
	private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z0-9]+(?:\\.[A-Za-z0-9_-]+)*)\\s*}}");
	private static final Map<String, List<Value>> VALUES = values();
	
	private WebhookPayloads() {}
	
	//region Available values
	@NonNull
	private static Map<String, List<Value>> values() {
		String digest = "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08";
		Value actor = text("actor", "The user that caused the event, null for a scheduled job", "alice");
		Value packageName = text("package", "The name of the package, null for a generic repository", "com.example:lib");
		Value version = text("version", "The version, null if the event is not about a single version", "1.4.0");
		Value type = text("type", "The type of the repository", "maven");
		
		ObjectNode problem = Json.object();
		String damaged = "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae";
		problem.put("kind", "digest").put("sha256", digest).put("expectedSize", 2048).put("actualSize", 2048).put("actualSha256", damaged);
		ObjectNode findings = Json.object();
		findings.put("package", "com.example:lib").put("version", "1.4.0");
		ObjectNode finding = findings.putArray("vulnerabilities").addObject();
		finding.put("id", "GHSA-jfh8-c2jp-5v3q").put("severity", "critical").put("score", 10.0);
		finding.putArray("aliases").add("CVE-2021-44228");
		finding.put("summary", "Remote code injection in Log4j").put("component", "org.apache.logging.log4j:log4j-core 2.14.1");
		
		String file = "com/example/lib/1.4.0/lib-1.4.0.jar";
		Map<String, List<Value>> values = new LinkedHashMap<>();
		values.put(ARTIFACT_PUBLISHED, event(ARTIFACT_PUBLISHED, "The path of the file", file, actor));
		values.put(ARTIFACT_DELETED, event(ARTIFACT_DELETED, "The path of the file", file, actor));
		values.put(PACKAGE_DELETED, event(PACKAGE_DELETED, "The package and the version, or the path in a generic repository", "com.example:lib@1.4.0", packageName, version, actor));
		values.put(PACKAGE_PROMOTED, event(PACKAGE_PROMOTED, "The package and the version, or the path in a generic repository", "com.example:lib@1.4.0", packageName, version,
			text("source", "The repository the version was promoted from", "maven-staging"), text("mode", "Whether the version was copied or moved", "copy"), actor));
		values.put(PACKAGE_TAGGED, event(PACKAGE_TAGGED, "docker-releases", "The image and the tag", "team/app:1.4.0",
			text("package", "The name of the image", "team/app"), text("tag", "The tag that was created or moved", "1.4.0"),
			text("digest", "The digest of the manifest the tag points to", "sha256:" + digest), actor));
		values.put(REPOSITORY_CREATED, event(REPOSITORY_CREATED, "The type of the repository", "maven", type, actor));
		values.put(REPOSITORY_DELETED, event(REPOSITORY_DELETED, "The type of the repository", "maven", type, actor));
		values.put(INTEGRITY_PROBLEM, event(INTEGRITY_PROBLEM, "The path of the damaged file", file,
			new Value("details", "All details of the problem as an object", true, problem),
			text("kind", "The kind of the problem: missing, size or digest", "digest"),
			text("sha256", "The expected digest", digest),
			new Value("expectedSize", "The expected size in bytes", false, Json.MAPPER.valueToTree(2048)),
			new Value("actualSize", "The size found in the storage, null if unknown", false, Json.MAPPER.valueToTree(2048)),
			text("actualSha256", "The digest found in the storage, null if unknown", damaged)));
		values.put(VULNERABILITY_FOUND, event(VULNERABILITY_FOUND, "The package and the version", "com.example:lib@1.4.0",
			new Value("details", "The package, the version and the findings as an object", true, findings), packageName, version,
			new Value("vulnerabilities", "The new findings as a list of objects", false, findings.get("vulnerabilities")),
			new Value("count", "The number of new findings", false, Json.MAPPER.valueToTree(1)),
			text("severity", "The highest severity of the new findings", "critical")));
		return Collections.unmodifiableMap(values);
	}
	
	@NonNull
	private static List<Value> event(@NonNull String event, @NonNull String targetDescription, @NonNull String target, @NonNull Value @NonNull ... further) {
		return event(event, "maven-releases", targetDescription, target, further);
	}
	
	@NonNull
	private static List<Value> event(@NonNull String event, @NonNull String repository, @NonNull String targetDescription, @NonNull String target, @NonNull Value @NonNull ... further) {
		List<Value> values = new ArrayList<>(List.of(
			new Value("event", "The event type", true, Json.MAPPER.valueToTree(event)),
			new Value("repository", "The name of the repository", true, Json.MAPPER.valueToTree(repository)),
			new Value("repositoryType", "The type of the repository, repositories of different types can have the same name", false, Json.MAPPER.valueToTree(PACKAGE_TAGGED.equals(event) ? "oci" : "maven")),
			new Value("target", targetDescription, true, Json.MAPPER.valueToTree(target)),
			new Value("timestamp", "When the event happened, in UTC", true, Json.MAPPER.valueToTree("2026-01-31T12:00:00Z"))
		));
		values.addAll(List.of(further));
		return List.copyOf(values);
	}
	
	@NonNull
	private static Value text(@NonNull String name, @NonNull String description, @Nullable String sample) {
		return new Value(name, description, false, sample == null ? Json.MAPPER.nullNode() : Json.MAPPER.valueToTree(sample));
	}
	
	/**
	 * Returns the values a custom payload of the event type can include.<br>
	 *
	 * @throws IllegalArgumentException If the event type is unknown
	 */
	@NonNull
	public static List<Value> valuesOf(@NonNull String event) {
		List<Value> values = VALUES.get(event);
		if (values == null) {
			throw new IllegalArgumentException("Unknown event '" + event + "', allowed: " + EVENTS);
		}
		return values;
	}
	
	/**
	 * Creates an event with the sample values of the event type, to test what a webhook sends for it.<br>
	 *
	 * @param repository The repository of the event, null for the one of the samples
	 * @throws IllegalArgumentException If the event type is unknown
	 */
	@NonNull
	public static WebhookEvent sample(@NonNull String event, @Nullable RepositoryEntity repository) {
		Map<String, JsonNode> samples = new HashMap<>();
		valuesOf(event).forEach(value -> samples.put(value.name(), value.sample()));
		ObjectNode values = Json.object();
		samples.forEach((name, sample) -> {
			if (!Set.of("event", "repository", "repositoryType", "target", "timestamp", "details").contains(name)) {
				values.set(name, sample);
			}
		});
		return new WebhookEvent(event, null, samples.get("repository").asString(), samples.get("repositoryType").asString(), samples.get("target").asString(), (ObjectNode) samples.get("details"), null, values).at(repository);
	}
	//endregion
	
	//region Definition
	/**
	 * Validates custom payloads and paths and converts them into the stored form.<br>
	 *
	 * @throws IllegalArgumentException If a payload or a path is invalid
	 */
	@NonNull
	public static Stored serialize(@NonNull List<WebhookPayload> payloads) {
		ObjectNode paths = Json.object();
		ObjectNode stored = Json.object();
		Set<String> events = new HashSet<>();
		for (WebhookPayload payload : payloads) {
			if (payload == null || payload.event() == null) {
				throw new IllegalArgumentException("A payload needs an event");
			}
			String event = payload.event().strip().toLowerCase(Locale.ROOT);
			Set<String> available = new HashSet<>();
			valuesOf(event).forEach(value -> available.add(value.name()));
			if (!events.add(event)) {
				throw new IllegalArgumentException("The event '" + event + "' has more than one payload");
			}
			String path = normalizePath(event, payload.path());
			if (path != null) {
				paths.put(event, path);
			}
			if (payload.template() == null) {
				continue;
			}
			JsonNode template = Json.MAPPER.valueToTree(payload.template());
			if (!template.isContainer()) {
				throw new IllegalArgumentException("The payload of '" + event + "' must be a json object or list");
			}
			validate(event, template, available, 1);
			if (Json.write(template).length() > MAX_TEMPLATE_LENGTH) {
				throw new IllegalArgumentException("The payload of '" + event + "' must have at most " + MAX_TEMPLATE_LENGTH + " characters");
			}
			stored.set(event, template);
		}
		return new Stored(stored.isEmpty() ? null : Json.write(stored), paths.isEmpty() ? null : Json.write(paths));
	}
	
	@Nullable
	private static String normalizePath(@NonNull String event, @Nullable String path) {
		if (path == null || path.isBlank() || "/".equals(path.strip())) {
			return null;
		}
		String stripped = path.strip();
		String normalized = stripped.startsWith("/") || stripped.startsWith("?") ? stripped : "/" + stripped;
		if (normalized.length() > MAX_PATH_LENGTH) {
			throw new IllegalArgumentException("The path of '" + event + "' must have at most " + MAX_PATH_LENGTH + " characters");
		}
		if (normalized.contains("://") || normalized.contains("#") || Arrays.asList(normalized.split("\\?", 2)[0].split("/")).contains("..")) {
			throw new IllegalArgumentException("The path of '" + event + "' must be a path below the url, without '..' and '#'");
		}
		try {
			URI.create("http://localhost" + normalized);
		} catch (IllegalArgumentException e) {
			throw new IllegalArgumentException("The path of '" + event + "' has characters that are not allowed in a url");
		}
		return normalized;
	}
	
	/**
	 * Returns the url an event is sent to, the path of the event is appended to the path of the url and its query to the query of the url.<br>
	 *
	 * @param paths The stored paths of the webhook, null if it has none
	 */
	@NonNull
	public static String url(@NonNull String base, @Nullable String paths, @NonNull String event) {
		String path = paths == null ? null : Json.text(Json.parseObject(paths), event);
		if (path == null) {
			return base;
		}
		String[] url = base.split("#", 2)[0].split("\\?", 2);
		String[] appended = path.split("\\?", 2);
		String joined = appended[0].isEmpty() ? url[0] : url[0].replaceAll("/+$", "") + appended[0];
		StringJoiner query = new StringJoiner("&");
		for (String[] parts : List.of(url, appended)) {
			if (parts.length == 2 && !parts[1].isEmpty()) {
				query.add(parts[1]);
			}
		}
		return query.length() == 0 ? joined : joined + "?" + query;
	}
	
	private static void validate(@NonNull String event, @NonNull JsonNode template, @NonNull Set<String> available, int depth) {
		if (depth > MAX_DEPTH) {
			throw new IllegalArgumentException("The payload of '" + event + "' must be nested at most " + MAX_DEPTH + " levels deep");
		}
		if (template.has(EACH) || template.has(ITEM)) {
			if (template.size() != 2 || !template.has(ITEM) || !template.path(EACH).isString()) {
				throw new IllegalArgumentException("A repeated list of '" + event + "' needs exactly the fields '" + EACH + "' with the name of a list and '" + ITEM + "'");
			}
			String name = template.get(EACH).asString().split("\\.", 2)[0];
			if (!available.contains(name)) {
				throw new IllegalArgumentException("The event '" + event + "' has no value '" + name + "' to repeat, available: " + String.join(", ", new TreeSet<>(available)));
			}
			Set<String> inside = new HashSet<>(available);
			inside.add("item");
			validate(event, template.get(ITEM), inside, depth + 1);
			return;
		}
		if (template.isString()) {
			Matcher matcher = PLACEHOLDER.matcher(template.asString());
			while (matcher.find()) {
				String name = matcher.group(1).split("\\.", 2)[0];
				if (!available.contains(name)) {
					throw new IllegalArgumentException("The event '" + event + "' has no value '" + name + "', available: " + String.join(", ", new TreeSet<>(available)));
				}
			}
		}
		for (JsonNode child : template) {
			validate(event, child, available, depth + 1);
		}
	}
	
	/**
	 * Reads the custom payloads and paths from their stored form, events that have neither are left out.<br>
	 */
	@NonNull
	public static List<WebhookPayload> deserialize(@NonNull Stored stored) {
		ObjectNode templates = Json.parseObject(stored.templates());
		ObjectNode paths = Json.parseObject(stored.paths());
		return EVENTS.stream().filter(event -> templates.has(event) || paths.has(event)).map(event -> new WebhookPayload(event, Json.text(paths, event), templates.get(event))).toList();
	}
	//endregion
	
	//region Rendering
	/**
	 * Creates the request body of an event.<br>
	 *
	 * @param stored The stored custom payloads of the webhook, null if it has none
	 */
	@NonNull
	public static String render(@Nullable String stored, @NonNull WebhookEvent event, @NonNull Instant timestamp) {
		ObjectNode standard = Json.object();
		standard.put("event", event.type());
		standard.put("repository", event.repository());
		standard.put("target", event.target());
		standard.put("timestamp", timestamp.toString());
		if (event.details() != null) {
			standard.set("details", event.details());
		}
		JsonNode template = stored == null ? null : Json.parseObject(stored).get(event.type());
		return Json.write(template == null ? standard : new Renderer(standard, event).fill(template, null));
	}
	
	/**
	 * Fills the template of one event, it counts the repeated entries of the whole payload.<br>
	 */
	private static final class Renderer {
		
		private final ObjectNode standard;
		private final WebhookEvent event;
		private int repeated;
		
		private Renderer(@NonNull ObjectNode standard, @NonNull WebhookEvent event) {
			this.standard = standard;
			this.event = event;
		}
		
		@NonNull
		private JsonNode fill(@NonNull JsonNode template, @Nullable JsonNode item) {
			if (template.isObject() && template.has(EACH) && template.has(ITEM)) {
				ArrayNode filled = Json.array();
				JsonNode entries = this.resolve(template.get(EACH).asString(""), item);
				if (entries.isArray()) {
					for (JsonNode entry : entries) {
						if (++this.repeated > MAX_REPEATED) {
							break;
						}
						filled.add(this.fill(template.get(ITEM), entry));
					}
				}
				return filled;
			}
			if (template.isObject()) {
				ObjectNode filled = Json.object();
				template.properties().forEach(entry -> filled.set(entry.getKey(), this.fill(entry.getValue(), item)));
				return filled;
			}
			if (template.isArray()) {
				ArrayNode filled = Json.array();
				template.forEach(child -> filled.add(this.fill(child, item)));
				return filled;
			}
			if (!template.isString()) {
				return template;
			}
			Matcher whole = PLACEHOLDER.matcher(template.asString().strip());
			if (whole.matches()) {
				return this.resolve(whole.group(1), item);
			}
			return Json.MAPPER.valueToTree(PLACEHOLDER.matcher(template.asString()).replaceAll(match -> {
				JsonNode value = this.resolve(match.group(1), item);
				return Matcher.quoteReplacement(value.isNull() ? "" : value.isString() ? value.asString() : Json.write(value));
			}));
		}
		
		@NonNull
		private JsonNode resolve(@NonNull String placeholder, @Nullable JsonNode item) {
			String[] path = placeholder.split("\\.");
			JsonNode value = path.length == 0 ? null : item != null && "item".equals(path[0]) ? item : this.value(path[0]);
			for (int i = 1; i < path.length && value != null; i++) {
				value = value.isArray() ? path[i].matches("\\d{1,6}") ? value.get(Integer.parseInt(path[i])) : null : value.get(path[i]);
			}
			return value == null ? Json.MAPPER.nullNode() : value;
		}
		
		@Nullable
		private JsonNode value(@NonNull String name) {
			if ("repositoryType".equals(name)) {
				return Json.MAPPER.valueToTree(this.event.repositoryType());
			}
			for (ObjectNode source : Arrays.asList(this.standard, this.event.values(), this.event.details())) {
				JsonNode value = source == null ? null : source.get(name);
				if (value != null) {
					return value;
				}
			}
			return null;
		}
	}
	//endregion
	
	/**
	 * A value a custom payload can include.<br>
	 *
	 * @param name The name of the placeholder
	 * @param description What the value is
	 * @param standard Whether the standard payload has a field with this value
	 * @param sample An example of the value
	 */
	public record Value(@NonNull String name, @NonNull String description, boolean standard, @NonNull JsonNode sample) {}
	
	/**
	 * The custom payloads of a webhook as they are stored.<br>
	 *
	 * @param templates The templates by event type as json, null if every event has the standard payload
	 * @param paths The paths by event type as json, null if no event has one
	 */
	public record Stored(@Nullable String templates, @Nullable String paths) {
		
		public static final Stored NONE = new Stored(null, null);
	}
}
