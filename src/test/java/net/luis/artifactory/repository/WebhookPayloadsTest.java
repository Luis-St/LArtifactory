package net.luis.artifactory.repository;

import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.dto.WebhookPayload;
import net.luis.artifactory.util.Json;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class WebhookPayloadsTest {
	
	private static RepositoryEntity repository(String name) {
		return new RepositoryEntity(name, name, "maven", null, true, false, Instant.now(), null);
	}
	
	private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
	
	private static String stored(String event, String template) {
		return WebhookPayloads.serialize(List.of(new WebhookPayload(event, null, Json.parse(template)))).templates();
	}
	
	private static JsonNode render(String stored, WebhookEvent event) {
		return Json.parse(WebhookPayloads.render(stored, event, NOW));
	}
	
	private static void assertInvalid(String template) {
		assertThrows(IllegalArgumentException.class, () -> stored(WebhookService.ARTIFACT_PUBLISHED, template));
	}
	
	@Test
	void standardPayloadIsUnchanged() {
		WebhookEvent event = WebhookEvent.of(WebhookService.ARTIFACT_PUBLISHED, repository("releases"), "a.jar").with("actor", "alice");
		String expected = "{\"event\":\"artifact.published\",\"repository\":\"releases\",\"target\":\"a.jar\",\"timestamp\":\"2026-01-01T00:00:00Z\"}";
		assertEquals(expected, WebhookPayloads.render(null, event, NOW));
		assertEquals(expected, WebhookPayloads.render(stored(WebhookService.PACKAGE_DELETED, "{\"a\":\"b\"}"), event, NOW), "another event is customized");
		assertEquals(expected, WebhookPayloads.render("not json", event, NOW));
	}
	
	@Test
	void templateKeepsItsStructureAndFillsTexts() {
		ObjectNode details = Json.object().put("expectedSize", 12);
		details.putArray("list").addObject().put("id", "first");
		WebhookEvent event = WebhookEvent.ofId(WebhookService.INTEGRITY_PROBLEM, null, "$1 \\ {{event}}", details).at(repository("releases"));
		JsonNode body = render(stored(WebhookService.INTEGRITY_PROBLEM, """
			{"content": "{{target}} in {{ repositoryType }} {{ repository }}: {{expectedSize}}{{actualSize}}",
			 "data": {"size": "{{expectedSize}}", "actual": "{{actualSize}}", "all": " {{details}} "},
			 "embeds": [{"title": "{{details.list.0.id}}", "missing": "{{details.list.7.id}}", "word": "{{details.list.x}}"}, 1.5, true, null, []]}
			"""), event);
		assertEquals("$1 \\ {{event}} in maven releases: 12", body.get("content").asString(), "inserted values are not expanded again");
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
		assertEquals(WebhookPayloads.Stored.NONE, WebhookPayloads.serialize(List.of()));
		assertEquals(WebhookPayloads.Stored.NONE, WebhookPayloads.serialize(List.of(new WebhookPayload(WebhookService.ARTIFACT_PUBLISHED, " / ", null))));
		List<WebhookPayload> payloads = List.of(
			new WebhookPayload(WebhookService.ARTIFACT_PUBLISHED, "/published", Json.parse("{\"text\":[\"{{target}}\"]}")),
			new WebhookPayload(WebhookService.ARTIFACT_DELETED, "?a=b", null),
			new WebhookPayload(WebhookService.PACKAGE_DELETED, null, Json.parse("{}")));
		assertEquals(payloads, WebhookPayloads.deserialize(WebhookPayloads.serialize(payloads)));
	}
	
	private static String url(String base, String path) {
		return WebhookPayloads.url(base, WebhookPayloads.serialize(List.of(new WebhookPayload(WebhookService.ARTIFACT_PUBLISHED, path, null))).paths(), WebhookService.ARTIFACT_PUBLISHED);
	}
	
	@Test
	void pathIsAppendedToTheUrl() {
		assertEquals("https://a.example/hook", url("https://a.example/hook", null));
		assertEquals("https://a.example/hook/x/y", url("https://a.example/hook", "x/y"));
		assertEquals("https://a.example/hook/x", url("https://a.example/hook/", " /x "));
		assertEquals("https://a.example/x", url("https://a.example", "/x"));
		assertEquals("https://a.example/hook/x?token=1&b=2", url("https://a.example/hook?token=1#top", "/x?b=2"));
		assertEquals("https://a.example/hook?b=2", url("https://a.example/hook", "?b=2"));
		assertEquals("https://a.example", WebhookPayloads.url("https://a.example", "{\"artifact.deleted\":\"/x\"}", WebhookService.ARTIFACT_PUBLISHED), "only the event with the path");
		for (String invalid : List.of("/../admin", "https://evil.example/x", "/a#b", "/a b", "/{{target}}", "/" + "x".repeat(WebhookPayloads.MAX_PATH_LENGTH))) {
			assertThrows(IllegalArgumentException.class, () -> url("https://a.example", invalid), invalid);
		}
	}
	
	@Test
	void listsAreRepeated() {
		ObjectNode details = (ObjectNode) Json.parse("{\"vulnerabilities\":[{\"id\":\"A\",\"aliases\":[\"1\",\"2\"]},{\"id\":\"B\",\"aliases\":[]},{\"id\":\"C\"}]}");
		WebhookEvent event = WebhookEvent.ofId(WebhookService.VULNERABILITY_FOUND, null, "lib@1", details).at(repository("releases"));
		JsonNode body = render(stored(WebhookService.VULNERABILITY_FOUND, """
			{"list": {"$each": "vulnerabilities", "$item": {"name": "{{item.id}} of {{target}}", "also": {"$each": "item.aliases", "$item": "CVE-{{item}}"}}},
			 "ids": {"$each": "details.vulnerabilities", "$item": "{{item.id}}"}, "none": {"$each": "package", "$item": 1}}
			"""), event);
		assertEquals(Json.parse("""
			{"list": [{"name": "A of lib@1", "also": ["CVE-1", "CVE-2"]}, {"name": "B of lib@1", "also": []}, {"name": "C of lib@1", "also": []}], "ids": ["A", "B", "C"], "none": []}
			"""), body);
	}
	
	@Test
	void repeatedListsAreLimited() {
		ObjectNode details = Json.object();
		for (int i = 0; i < 200; i++) {
			details.withArray("vulnerabilities").add(i);
		}
		String nested = "{\"$each\":\"vulnerabilities\",\"$item\":{\"$each\":\"vulnerabilities\",\"$item\":{\"$each\":\"vulnerabilities\",\"$item\":1}}}";
		String body = WebhookPayloads.render(stored(WebhookService.VULNERABILITY_FOUND, nested), WebhookEvent.ofId(WebhookService.VULNERABILITY_FOUND, null, "a", details).at(repository("releases")), NOW);
		assertTrue(body.length() < 3 * WebhookPayloads.MAX_REPEATED, String.valueOf(body.length()));
	}
	
	@Test
	void invalidRepeatedListsAreRejected() {
		assertInvalid("{\"a\":\"{{item}}\"}");
		assertInvalid("{\"$each\":\"unknown\",\"$item\":1}");
		assertInvalid("{\"$each\":\"target\"}");
		assertInvalid("{\"$item\":1}");
		assertInvalid("{\"$each\":1,\"$item\":1}");
		assertInvalid("{\"$each\":\"target\",\"$item\":1,\"more\":1}");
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
