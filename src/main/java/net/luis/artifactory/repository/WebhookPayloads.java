package net.luis.artifactory.repository;

import net.luis.artifactory.dto.WebhookPayload;
import net.luis.artifactory.dto.WebhookPayloadField;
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
 *     A custom payload is a list of named fields whose values are texts with placeholders. It is stored as a json object
 *     that maps the event type to its fields.
 * </p>
 */
public final class WebhookPayloads {
	
	public static final int MAX_FIELDS = 50;
	public static final int MAX_NAME_LENGTH = 128;
	public static final int MAX_VALUE_LENGTH = 2048;
	
	private static final Pattern PLACEHOLDER = Pattern.compile("\\{\\{\\s*([A-Za-z0-9]+)\\s*}}");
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
			if (payload.fields() == null || payload.fields().isEmpty()) {
				continue;
			}
			if (payload.fields().size() > MAX_FIELDS) {
				throw new IllegalArgumentException("The payload of '" + event + "' must have at most " + MAX_FIELDS + " fields");
			}
			ArrayNode fields = stored.putArray(event);
			Set<String> names = new LinkedHashSet<>();
			for (WebhookPayloadField field : payload.fields()) {
				String name = field == null || field.name() == null ? "" : field.name().strip();
				String value = field == null || field.value() == null ? "" : field.value();
				validateField(event, name, value, available);
				if (!names.add(name)) {
					throw new IllegalArgumentException("The payload of '" + event + "' has the field '" + name + "' more than once");
				}
				fields.addObject().put("name", name).put("value", value);
			}
			for (String name : names) {
				for (int dot = name.indexOf('.'); dot >= 0; dot = name.indexOf('.', dot + 1)) {
					if (names.contains(name.substring(0, dot))) {
						throw new IllegalArgumentException("The field '" + name.substring(0, dot) + "' of '" + event + "' can not have a value and contain '" + name + "'");
					}
				}
			}
		}
		return stored.isEmpty() ? null : Json.write(stored);
	}
	
	private static void validateField(@NonNull String event, @NonNull String name, @NonNull String value, @NonNull Set<String> available) {
		if (name.isEmpty()) {
			throw new IllegalArgumentException("A field of the payload of '" + event + "' has no name");
		}
		if (name.length() > MAX_NAME_LENGTH) {
			throw new IllegalArgumentException("A field name must have at most " + MAX_NAME_LENGTH + " characters");
		}
		for (String part : name.split("\\.", -1)) {
			if (part.isBlank()) {
				throw new IllegalArgumentException("The field name '" + name + "' of '" + event + "' has an empty part");
			}
		}
		if (value.length() > MAX_VALUE_LENGTH) {
			throw new IllegalArgumentException("The value of '" + name + "' must have at most " + MAX_VALUE_LENGTH + " characters");
		}
		Matcher matcher = PLACEHOLDER.matcher(value);
		while (matcher.find()) {
			if (!available.contains(matcher.group(1))) {
				throw new IllegalArgumentException("The event '" + event + "' has no value '" + matcher.group(1) + "', available: " + String.join(", ", new TreeSet<>(available)));
			}
		}
	}
	
	/**
	 * Reads the custom payloads from their stored form, events with the standard payload are left out.<br>
	 */
	@NonNull
	public static List<WebhookPayload> deserialize(@Nullable String stored) {
		List<WebhookPayload> payloads = new ArrayList<>();
		for (Map.Entry<String, JsonNode> entry : Json.parseObject(stored).properties()) {
			List<WebhookPayloadField> fields = fields(entry.getValue());
			if (!fields.isEmpty()) {
				payloads.add(new WebhookPayload(entry.getKey(), fields));
			}
		}
		return payloads;
	}
	
	@NonNull
	private static List<WebhookPayloadField> fields(@Nullable JsonNode stored) {
		List<WebhookPayloadField> fields = new ArrayList<>();
		if (stored != null && stored.isArray()) {
			for (JsonNode field : stored) {
				fields.add(new WebhookPayloadField(Json.text(field, "name", ""), Json.text(field, "value", "")));
			}
		}
		return fields;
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
		List<WebhookPayloadField> fields = stored == null ? List.of() : fields(Json.parseObject(stored).get(event.type()));
		if (fields.isEmpty()) {
			return Json.write(standard);
		}
		ObjectNode body = Json.object();
		for (WebhookPayloadField field : fields) {
			String[] path = Objects.requireNonNull(field.name()).split("\\.", -1);
			ObjectNode parent = body;
			for (int i = 0; i < path.length - 1; i++) {
				parent = parent.get(path[i]) instanceof ObjectNode child ? child : parent.putObject(path[i]);
			}
			parent.set(path[path.length - 1], value(Objects.requireNonNull(field.value()), standard, event));
		}
		return Json.write(body);
	}
	
	@NonNull
	private static JsonNode value(@NonNull String template, @NonNull ObjectNode standard, @NonNull WebhookEvent event) {
		Matcher whole = PLACEHOLDER.matcher(template.strip());
		if (whole.matches()) {
			// Copied, because fields that are nested into an object would otherwise be added to the shared details of the event
			return resolve(whole.group(1), standard, event).deepCopy();
		}
		return Json.MAPPER.valueToTree(PLACEHOLDER.matcher(template).replaceAll(match -> {
			JsonNode value = resolve(match.group(1), standard, event);
			return Matcher.quoteReplacement(value.isNull() ? "" : value.isString() ? value.asString() : Json.write(value));
		}));
	}
	
	@NonNull
	private static JsonNode resolve(@NonNull String name, @NonNull ObjectNode standard, @NonNull WebhookEvent event) {
		for (ObjectNode source : Arrays.asList(standard, event.values(), event.details())) {
			JsonNode value = source == null ? null : source.get(name);
			if (value != null) {
				return value;
			}
		}
		return Json.MAPPER.nullNode();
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
