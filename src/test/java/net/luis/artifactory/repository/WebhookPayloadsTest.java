package net.luis.artifactory.repository;

import net.luis.artifactory.dto.WebhookPayload;
import net.luis.artifactory.dto.WebhookPayloadField;
import net.luis.artifactory.util.Json;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class WebhookPayloadsTest {
	
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
	
	private static String stored(String event, String... namesAndValues) {
		List<WebhookPayloadField> fields = new ArrayList<>();
		for (int i = 0; i < namesAndValues.length; i += 2) {
			fields.add(new WebhookPayloadField(namesAndValues[i], namesAndValues[i + 1]));
		}
		return WebhookPayloads.serialize(List.of(new WebhookPayload(event, fields)));
	}
	
	private static JsonNode render(String stored, WebhookEvent event) {
		return Json.parse(WebhookPayloads.render(stored, event, NOW));
	}
	
	private static void assertInvalid(String... namesAndValues) {
		assertThrows(IllegalArgumentException.class, () -> stored(WebhookService.ARTIFACT_PUBLISHED, namesAndValues));
	}
	
	@Test
	void standardPayloadIsUnchanged() {
		WebhookEvent event = WebhookEvent.of(WebhookService.ARTIFACT_PUBLISHED, "releases", "a.jar").with("actor", "alice");
		String expected = "{\"event\":\"artifact.published\",\"repository\":\"releases\",\"target\":\"a.jar\",\"timestamp\":\"2026-01-01T00:00:00Z\"}";
		assertEquals(expected, WebhookPayloads.render(null, event, NOW));
		assertEquals(expected, WebhookPayloads.render(stored(WebhookService.PACKAGE_DELETED, "a", "b"), event, NOW), "another event is customized");
		assertEquals(expected, WebhookPayloads.render("not json", event, NOW));
	}
	
	@Test
	void customPayloadHasTextsNestingAndTypes() {
		ObjectNode details = Json.object().put("expectedSize", 12);
		WebhookEvent event = WebhookEvent.of(WebhookService.INTEGRITY_PROBLEM, "releases", "$1 \\ {{event}}", details);
		JsonNode body = render(stored(WebhookService.INTEGRITY_PROBLEM,
			"content", "{{target}} in {{ repository }}: {{expectedSize}}{{actualSize}}", "data.size", "{{expectedSize}}", "data.actual", "{{actualSize}}", "data.all", " {{details}} ", "fixed", "x"), event);
		assertEquals("$1 \\ {{event}} in releases: 12", body.get("content").asString(), "inserted values are not expanded again");
		assertTrue(body.get("data").get("size").isNumber());
		assertTrue(body.get("data").get("actual").isNull());
		assertEquals(details, body.get("data").get("all"));
		assertEquals("x", body.get("fixed").asString());
		assertEquals(3, body.size());
	}
	
	@Test
	void nestingIntoAnInsertedObjectDoesNotChangeTheEvent() {
		ObjectNode details = Json.object().put("kind", "size");
		String restored = "{\"integrity.problem\":[{\"name\":\"d\",\"value\":\"{{details}}\"},{\"name\":\"d.x\",\"value\":\"y\"}]}";
		render(restored, WebhookEvent.of(WebhookService.INTEGRITY_PROBLEM, "releases", "a", details));
		assertEquals(1, details.size());
	}
	
	@Test
	void invalidPayloadsAreRejected() {
		assertInvalid("", "x");
		assertInvalid("a..b", "x");
		assertInvalid("a", "x", "a ", "y");
		assertInvalid("a", "x", "a.b", "y");
		assertInvalid("a.b.c", "x", "a.b", "y");
		assertInvalid("a", "{{severity}}");
		assertInvalid("a", "x".repeat(WebhookPayloads.MAX_VALUE_LENGTH + 1));
		assertThrows(IllegalArgumentException.class, () -> stored("unknown", "a", "b"));
		assertThrows(IllegalArgumentException.class, () -> stored(WebhookService.PING, "a", "b"));
	}
	
	@Test
	void payloadsRoundTripAndEmptyOnesAreDropped() {
		assertNull(WebhookPayloads.serialize(List.of()));
		assertNull(stored(WebhookService.ARTIFACT_PUBLISHED));
		List<WebhookPayload> payloads = List.of(new WebhookPayload(WebhookService.ARTIFACT_PUBLISHED, List.of(new WebhookPayloadField("text", "{{target}}"))));
		assertEquals(payloads, WebhookPayloads.deserialize(WebhookPayloads.serialize(payloads)));
	}
	
	@Test
	void everyEventHasSamplesForItsStandardPayload() {
		for (String event : WebhookService.EVENTS) {
			JsonNode body = render(null, WebhookPayloads.sample(event, null));
			Set<String> standard = new HashSet<>();
			WebhookPayloads.valuesOf(event).stream().filter(WebhookPayloads.Value::standard).forEach(value -> standard.add(value.name()));
			assertEquals(standard, new HashSet<>(body.propertyNames()), event);
		}
	}
}
