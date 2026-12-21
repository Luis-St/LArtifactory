package net.luis.artifactory.repository;

import net.luis.artifactory.dto.WebhookPayload;
import net.luis.artifactory.util.Json;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static net.luis.artifactory.repository.WebhookService.*;

/**
 * The request bodies of webhooks: the standard payload every event has, and the custom payloads a webhook can define per event type.<br>
 * <p>
 *     A custom payload is a json object or list whose texts can have placeholders. A dot reaches into a value, {@code {{vulnerabilities.0.id}}}.
 *     The payloads are stored as a json object that maps the event type to its template.
 * </p>
 */
public final class WebhookPayloads {
	
	public static final int MAX_TEMPLATE_LENGTH = 65_536;
	public static final int MAX_DEPTH = 20;
	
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
		problem.put("kind", "size").put("sha256", digest).put("expectedSize", 2048).put("actualSize", 1024);
		ObjectNode findings = Json.object();
		findings.put("package", "com.example:lib").put("version", "1.4.0");
		ObjectNode finding = findings.putArray("vulnerabilities").addObject();
		finding.put("id", "GHSA-jfh8-c2jp-5v3q").put("severity", "critical").put("score", 10.0);
		finding.putArray("aliases").add("CVE-2021-44228");
		finding.put("summary", "Remote code injection in Log4j");
		
		String file = "com/example/lib/1.4.0/lib-1.4.0.jar";
		Map<String, List<Value>> values = new LinkedHashMap<>();
		values.put(ARTIFACT_PUBLISHED, event(ARTIFACT_PUBLISHED, "The path of the file", file, actor));
		values.put(ARTIFACT_DELETED, event(ARTIFACT_DELETED, "The path of the file", file, actor));
		values.put(PACKAGE_DELETED, event(PACKAGE_DELETED, "The package and the version, or the path in a generic repository", "com.example:lib@1.4.0", packageName, version, actor));
		values.put(PACKAGE_PROMOTED, event(PACKAGE_PROMOTED, "The package and the version, or the path in a generic repository", "com.example:lib@1.4.0", packageName, version,
			text("source", "The repository the version was promoted from", "maven-staging"), text("mode", "Whether the version was copied or moved", "copy"), actor));
		values.put(REPOSITORY_CREATED, event(REPOSITORY_CREATED, "The type of the repository", "maven", type, actor));
		values.put(REPOSITORY_DELETED, event(REPOSITORY_DELETED, "The type of the repository", "maven", type, actor));
		values.put(INTEGRITY_PROBLEM, event(INTEGRITY_PROBLEM, "The path of the damaged file", file,
			new Value("details", "All details of the problem as an object", true, problem),
			text("kind", "The kind of the problem: missing, size or digest", "size"),
			text("sha256", "The expected digest", digest),
			new Value("expectedSize", "The expected size in bytes", false, Json.MAPPER.valueToTree(2048)),
			new Value("actualSize", "The size found in the storage, null if unknown", false, Json.MAPPER.valueToTree(1024)),
			text("actualSha256", "The digest found in the storage, null if unknown", null)));
		values.put(VULNERABILITY_FOUND, event(VULNERABILITY_FOUND, "The package and the version", "com.example:lib@1.4.0",
			new Value("details", "The package, the version and the findings as an object", true, findings), packageName, version,
			new Value("vulnerabilities", "The new findings as a list of objects", false, findings.get("vulnerabilities")),
			new Value("count", "The number of new findings", false, Json.MAPPER.valueToTree(1)),
			text("severity", "The highest severity of the new findings", "critical")));
		return Collections.unmodifiableMap(values);
	}
	
	@NonNull
	private static List<Value> event(@NonNull String event, @NonNull String targetDescription, @NonNull String target, @NonNull Value @NonNull ... further) {
		List<Value> values = new ArrayList<>(List.of(
			new Value("event", "The event type", true, Json.MAPPER.valueToTree(event)),
			new Value("repository", "The name of the repository", true, Json.MAPPER.valueToTree("maven-releases")),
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
	public static WebhookEvent sample(@NonNull String event, @Nullable String repository) {
		Map<String, JsonNode> samples = new HashMap<>();
		valuesOf(event).forEach(value -> samples.put(value.name(), value.sample()));
		ObjectNode values = Json.object();
		samples.forEach((name, sample) -> {
			if (!Set.of("event", "repository", "target", "timestamp", "details").contains(name)) {
				values.set(name, sample);
			}
		});
		return new WebhookEvent(event, repository == null ? samples.get("repository").asString() : repository, samples.get("target").asString(), (ObjectNode) samples.get("details"), values);
	}
	//endregion
	
	//region Definition
	/**
	 * Validates custom payloads and converts them into the stored form.<br>
	 *
	 * @return The stored form, null if every event has the standard payload
	 * @throws IllegalArgumentException If a payload is invalid
	 */
	@Nullable
	public static String serialize(@NonNull List<WebhookPayload> payloads) {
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
		return stored.isEmpty() ? null : Json.write(stored);
	}
	
	private static void validate(@NonNull String event, @NonNull JsonNode template, @NonNull Set<String> available, int depth) {
		if (depth > MAX_DEPTH) {
			throw new IllegalArgumentException("The payload of '" + event + "' must be nested at most " + MAX_DEPTH + " levels deep");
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
	 * Reads the custom payloads from their stored form, events with the standard payload are left out.<br>
	 */
	@NonNull
	public static List<WebhookPayload> deserialize(@Nullable String stored) {
		List<WebhookPayload> payloads = new ArrayList<>();
		for (Map.Entry<String, JsonNode> entry : Json.parseObject(stored).properties()) {
			payloads.add(new WebhookPayload(entry.getKey(), entry.getValue()));
		}
		return payloads;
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
		return Json.write(template == null ? standard : fill(template, standard, event));
	}
	
	@NonNull
	private static JsonNode fill(@NonNull JsonNode template, @NonNull ObjectNode standard, @NonNull WebhookEvent event) {
		if (template.isObject()) {
			ObjectNode filled = Json.object();
			template.properties().forEach(entry -> filled.set(entry.getKey(), fill(entry.getValue(), standard, event)));
			return filled;
		}
		if (template.isArray()) {
			ArrayNode filled = Json.array();
			template.forEach(child -> filled.add(fill(child, standard, event)));
			return filled;
		}
		if (!template.isString()) {
			return template;
		}
		Matcher whole = PLACEHOLDER.matcher(template.asString().strip());
		if (whole.matches()) {
			return resolve(whole.group(1), standard, event);
		}
		return Json.MAPPER.valueToTree(PLACEHOLDER.matcher(template.asString()).replaceAll(match -> {
			JsonNode value = resolve(match.group(1), standard, event);
			return Matcher.quoteReplacement(value.isNull() ? "" : value.isString() ? value.asString() : Json.write(value));
		}));
	}
	
	@NonNull
	private static JsonNode resolve(@NonNull String placeholder, @NonNull ObjectNode standard, @NonNull WebhookEvent event) {
		String[] path = placeholder.split("\\.");
		JsonNode value = value(path[0], standard, event);
		for (int i = 1; i < path.length && value != null; i++) {
			value = value.isArray() ? path[i].matches("\\d{1,6}") ? value.get(Integer.parseInt(path[i])) : null : value.get(path[i]);
		}
		return value == null ? Json.MAPPER.nullNode() : value;
	}
	
	@Nullable
	private static JsonNode value(@NonNull String name, @NonNull ObjectNode standard, @NonNull WebhookEvent event) {
		for (ObjectNode source : Arrays.asList(standard, event.values(), event.details())) {
			JsonNode value = source == null ? null : source.get(name);
			if (value != null) {
				return value;
			}
		}
		return null;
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
}
