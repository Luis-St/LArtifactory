package net.luis.artifactory.repository;

import net.luis.artifactory.dto.WebhookPayload;
import net.luis.artifactory.util.Json;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class WebhookPayloadsTest {
	
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
	
	private static String stored(String event, String template) {
		return WebhookPayloads.serialize(List.of(new WebhookPayload(event, Json.parse(template))));
	}
	
	private static JsonNode render(String stored, WebhookEvent event) {
		return Json.parse(WebhookPayloads.render(stored, event, NOW));
	}
	
	private static void assertInvalid(String template) {
		assertThrows(IllegalArgumentException.class, () -> stored(WebhookService.ARTIFACT_PUBLISHED, template));
	}
	
	@Test
	void standardPayloadIsUnchanged() {
		WebhookEvent event = WebhookEvent.of(WebhookService.ARTIFACT_PUBLISHED, "releases", "a.jar").with("actor", "alice");
		String expected = "{\"event\":\"artifact.published\",\"repository\":\"releases\",\"target\":\"a.jar\",\"timestamp\":\"2026-01-01T00:00:00Z\"}";
		assertEquals(expected, WebhookPayloads.render(null, event, NOW));
		assertEquals(expected, WebhookPayloads.render(stored(WebhookService.PACKAGE_DELETED, "{\"a\":\"b\"}"), event, NOW), "another event is customized");
		assertEquals(expected, WebhookPayloads.render("not json", event, NOW));
	}
	
	@Test
	void templateKeepsItsStructureAndFillsTexts() {
		ObjectNode details = Json.object().put("expectedSize", 12);
		details.putArray("list").addObject().put("id", "first");
		WebhookEvent event = WebhookEvent.of(WebhookService.INTEGRITY_PROBLEM, "releases", "$1 \\ {{event}}", details);
		JsonNode body = render(stored(WebhookService.INTEGRITY_PROBLEM, """
			{"content": "{{target}} in {{ repository }}: {{expectedSize}}{{actualSize}}",
			 "data": {"size": "{{expectedSize}}", "actual": "{{actualSize}}", "all": " {{details}} "},
			 "embeds": [{"title": "{{details.list.0.id}}", "missing": "{{details.list.7.id}}", "word": "{{details.list.x}}"}, 1.5, true, null, []]}
			"""), event);
		assertEquals("$1 \\ {{event}} in releases: 12", body.get("content").asString(), "inserted values are not expanded again");
		assertTrue(body.get("data").get("size").isNumber());
		assertTrue(body.get("data").get("actual").isNull());
		assertEquals(details, body.get("data").get("all"));
		assertEquals(Json.parse("[{\"title\":\"first\",\"missing\":null,\"word\":null},1.5,true,null,[]]"), body.get("embeds"));
	}
	
	@Test
	void invalidPayloadsAreRejected() {
		assertInvalid("\"text\"");
		assertInvalid("1");
		assertInvalid("{\"a\":[{\"b\":\"{{severity}}\"}]}");
		assertInvalid("{\"a\":\"{{severity.x}}\"}");
		assertInvalid("{\"a\":\"" + "x".repeat(WebhookPayloads.MAX_TEMPLATE_LENGTH) + "\"}");
		assertInvalid("[".repeat(WebhookPayloads.MAX_DEPTH + 1) + "]".repeat(WebhookPayloads.MAX_DEPTH + 1));
		assertThrows(IllegalArgumentException.class, () -> stored("unknown", "{}"));
		assertThrows(IllegalArgumentException.class, () -> stored(WebhookService.PING, "{}"));
	}
	
	@Test
	void payloadsRoundTripAndMissingTemplatesAreDropped() {
		assertNull(WebhookPayloads.serialize(List.of()));
		assertNull(WebhookPayloads.serialize(List.of(new WebhookPayload(WebhookService.ARTIFACT_PUBLISHED, null))));
		List<WebhookPayload> payloads = List.of(new WebhookPayload(WebhookService.ARTIFACT_PUBLISHED, Json.parse("{\"text\":[\"{{target}}\"]}")));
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
