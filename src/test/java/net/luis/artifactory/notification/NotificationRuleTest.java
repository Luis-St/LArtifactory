package net.luis.artifactory.notification;

import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.dto.NotificationEvent;
import net.luis.artifactory.repository.*;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Checks which events a mail notification reacts to and which conditions an event can have.<br>
 */
class NotificationRuleTest {
	
	private static final RepositoryEntity MAVEN = new RepositoryEntity("libs", "libs", "maven", null, true, false, Instant.now(), null);
	
	private static RepositoryEntity repository(String name) {
		return new RepositoryEntity(name, name, "maven", null, true, false, Instant.now(), null);
	}
	
	private static NotificationRule rule(List<String> repositories, boolean ownChanges, NotificationEvent... events) {
		return rule(repositories, List.of(), ownChanges, events);
	}
	
	private static NotificationRule rule(List<String> repositories, List<String> types, boolean ownChanges, NotificationEvent... events) {
		Map<String, NotificationEvent> byType = new LinkedHashMap<>();
		for (NotificationEvent event : events) {
			byType.put(event.event(), NotificationRule.validate(event));
		}
		return new NotificationRule("jane", byType, repositories, types, ownChanges);
	}
	
	private static NotificationEvent pattern(String event, String pattern) {
		return new NotificationEvent(event, pattern, null, null, null, null);
	}
	
	private static boolean matchesSample(NotificationEvent event) {
		return rule(null, false, event).matches(WebhookPayloads.sample(event.event(), repository("libs")), "alice", MAVEN);
	}
	
	@Test
	void matchesByEventRepositoryAndActor() {
		WebhookEvent published = WebhookEvent.of(WebhookService.ARTIFACT_PUBLISHED, repository("libs"), "a");
		NotificationRule some = rule(List.of("libs"), false, NotificationEvent.of("artifact.published"), NotificationEvent.of("repository.created"));
		assertTrue(some.matches(published, "bob", MAVEN));
		assertFalse(some.matches(published, "jane", MAVEN), "own change");
		assertFalse(some.matches(WebhookEvent.of(WebhookService.ARTIFACT_PUBLISHED, repository("other"), "a"), "bob", null));
		assertFalse(some.matches(WebhookEvent.of(WebhookService.ARTIFACT_DELETED, repository("libs"), "a"), "bob", MAVEN));
		assertTrue(some.matches(WebhookEvent.of(WebhookService.REPOSITORY_CREATED, repository("new"), "maven"), "bob", null), "a new repository can not be selected yet");
		assertTrue(rule(null, true, NotificationEvent.of("artifact.published")).matches(published, "jane", MAVEN));
	}
	
	@Test
	void typesIncludeEveryRepositoryOfThem() {
		NotificationRule maven = rule(List.of("tools"), List.of("maven"), false, NotificationEvent.of("artifact.published"), NotificationEvent.of("repository.created"), NotificationEvent.of("repository.deleted"));
		assertTrue(maven.matches(WebhookEvent.of("artifact.published", repository("libs"), "a"), "bob", MAVEN));
		assertTrue(maven.matches(WebhookEvent.of("artifact.published", repository("tools"), "a"), "bob", null), "chosen itself");
		RepositoryEntity npm = new RepositoryEntity("web", "web", "npm", null, true, false, Instant.now(), null);
		assertFalse(maven.matches(WebhookEvent.of("artifact.published", repository("web"), "a"), "bob", npm));
		for (String event : List.of("repository.created", "repository.deleted")) {
			assertTrue(maven.matches(WebhookEvent.of(event, repository("x"), "maven").with("type", "maven"), "bob", null), event);
			assertFalse(maven.matches(WebhookEvent.of(event, repository("x"), "npm").with("type", "npm"), "bob", null), event);
		}
	}
	
	@Test
	void patternSelectsPackagesAndPathsLikeAGrant() {
		for (String event : List.of("artifact.published", "package.deleted", "package.promoted", "integrity.problem", "vulnerability.found")) {
			assertTrue(matchesSample(pattern(event, "com.example:lib")), event);
			assertTrue(matchesSample(pattern(event, "com/example/**")), event);
			assertFalse(matchesSample(pattern(event, "com.other")), event);
		}
		RepositoryEntity oci = new RepositoryEntity("images", "images", "oci", null, true, false, Instant.now(), null);
		WebhookEvent tagged = WebhookPayloads.sample("package.tagged", repository("images"));
		assertTrue(rule(null, false, pattern("package.tagged", "team/app")).matches(tagged, "alice", oci));
		assertFalse(rule(null, false, pattern("package.tagged", "team/other")).matches(tagged, "alice", oci));
		assertFalse(rule(null, false, pattern("artifact.published", "a")).matches(WebhookEvent.of("artifact.published", repository("gone"), "a"), null, null), "the repository was deleted");
	}
	
	@Test
	void conditionsPerType() {
		assertTrue(matchesSample(new NotificationEvent("vulnerability.found", null, "critical", null, null, null)));
		WebhookEvent medium = WebhookEvent.of("vulnerability.found", repository("libs"), "a@1").with("severity", "medium");
		assertFalse(rule(null, false, new NotificationEvent("vulnerability.found", null, "high", null, null, null)).matches(medium, null, MAVEN));
		assertTrue(rule(null, false, new NotificationEvent("vulnerability.found", null, "low", null, null, null)).matches(medium, null, MAVEN));
		assertTrue(matchesSample(new NotificationEvent("integrity.problem", null, null, List.of("digest"), null, null)));
		assertFalse(matchesSample(new NotificationEvent("integrity.problem", null, null, List.of("missing", "size"), null, null)));
		assertTrue(matchesSample(new NotificationEvent("package.promoted", null, null, null, null, "copy")));
		assertFalse(matchesSample(new NotificationEvent("package.promoted", null, null, null, null, "move")));
		assertTrue(matchesSample(new NotificationEvent("repository.deleted", null, null, null, List.of("npm", "maven"), null)));
		assertFalse(matchesSample(new NotificationEvent("repository.created", null, null, null, List.of("npm"), null)));
	}
	
	@Test
	void rejectsConditionsThatDoNotFitTheEvent() {
		for (NotificationEvent event : List.of(
			new NotificationEvent("artifact.published", null, "high", null, null, null),
			new NotificationEvent("artifact.published", null, null, null, null, "copy"),
			new NotificationEvent("artifact.published", "/absolute", null, null, null, null),
			new NotificationEvent("vulnerability.found", null, "severe", null, null, null),
			new NotificationEvent("vulnerability.found", null, null, List.of("size"), null, null),
			new NotificationEvent("integrity.problem", null, null, List.of(), null, null),
			new NotificationEvent("package.promoted", null, null, null, null, "link"),
			new NotificationEvent("repository.created", "a", null, null, null, null),
			new NotificationEvent("repository.created", null, null, null, List.of("floppy"), null)
		)) {
			assertThrows(IllegalArgumentException.class, () -> NotificationRule.validate(event), event.toString());
		}
		assertNull(NotificationRule.validate(pattern("artifact.published", "  ")).pattern());
	}
}
