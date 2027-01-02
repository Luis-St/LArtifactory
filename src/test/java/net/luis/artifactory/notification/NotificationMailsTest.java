package net.luis.artifactory.notification;

import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.mail.Mail;
import net.luis.artifactory.repository.*;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Renders the mails about events.<br>
 */
class NotificationMailsTest {
	
	private static RepositoryEntity repository(String name) {
		return new RepositoryEntity(name, name, "maven", null, true, false, Instant.now(), null);
	}
	
	private static NotificationMails.Entry entry(WebhookEvent event, String actor) {
		return new NotificationMails.Entry(event, actor, null);
	}
	
	@Test
	void singleEventNamesItInTheSubject() {
		Mail mail = new NotificationMails("https://artifacts.example.com").events("jane", List.of(entry(WebhookEvent.of(WebhookService.ARTIFACT_PUBLISHED, repository("libs"), "a/<b>.jar"), "bob")));
		assertEquals("Artifact published in maven/libs", mail.subject());
		assertTrue(mail.text().contains("Hello jane,"), mail.text());
		assertTrue(mail.text().contains("- a/<b>.jar\n  by bob"), mail.text());
		assertTrue(mail.text().contains("https://artifacts.example.com/ui/#/repositories/maven/libs"), mail.text());
		assertTrue(mail.html().contains("a/&lt;b&gt;.jar"), mail.html());
	}
	
	@Test
	void everySampleEventRenders() {
		for (String event : WebhookService.EVENTS) {
			Mail mail = new NotificationMails(null).events("jane", List.of(entry(WebhookPayloads.sample(event, repository("maven-releases")), null)));
			assertTrue(mail.subject().contains("maven-releases"), mail.subject());
			assertFalse(mail.html().contains("href="), "no links without a public url");
		}
		Mail mail = new NotificationMails(null).events("jane", List.of(entry(WebhookPayloads.sample(WebhookService.VULNERABILITY_FOUND, null), null)));
		assertTrue(mail.text().contains("CVE-2021-44228 (critical)"), mail.text());
	}
	
	@Test
	void groupsAndLimitsManyEvents() {
		List<NotificationMails.Entry> entries = new ArrayList<>();
		for (int i = 0; i < NotificationMails.MAX_ENTRIES + 20; i++) {
			entries.add(entry(WebhookEvent.of(WebhookService.ARTIFACT_PUBLISHED, repository("libs"), "file-" + i + "\n"), null));
		}
		Mail mail = new NotificationMails(null).events("jane", entries);
		assertEquals("120 artifacts published in maven/libs", mail.subject());
		assertTrue(mail.text().contains("And 20 more."), mail.text());
		entries.add(entry(WebhookEvent.of(WebhookService.PACKAGE_DELETED, repository("libs"), "x@1"), null));
		assertEquals("121 new events on LArtifactory", new NotificationMails(null).events("jane", entries).subject());
	}
}
