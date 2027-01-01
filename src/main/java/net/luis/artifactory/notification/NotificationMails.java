package net.luis.artifactory.notification;

import net.luis.artifactory.mail.Mail;
import net.luis.artifactory.repository.WebhookEvent;
import net.luis.artifactory.vulnerability.Severity;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;

import java.util.*;

import static net.luis.artifactory.repository.WebhookService.*;

/**
 * The mails about events, in the layout of the {@link net.luis.artifactory.mail.AccountMails account mails}.<br>
 */
public class NotificationMails {
	
	/** The entries a mail lists at most, the others are only counted. */
	static final int MAX_ENTRIES = 100;
	private static final int MAX_LENGTH = 300;
	private static final int MAX_ADVISORIES = 5;
	
	private final @Nullable String baseUrl;
	
	/**
	 * @param baseUrl The public url of the server, used for the logo, the footer and the links, null if unknown
	 */
	public NotificationMails(@Nullable String baseUrl) {
		this.baseUrl = baseUrl;
	}
	
	/**
	 * A line of text without control characters, a path can contain them and the subject of a mail must not.<br>
	 */
	@NonNull
	private static String clean(@Nullable String value) {
		String line = Objects.requireNonNullElse(value, "").replaceAll("\\p{Cntrl}", " ");
		return line.length() > MAX_LENGTH ? line.substring(0, MAX_LENGTH) + "..." : line;
	}
	
	@NonNull
	private static String title(@NonNull String type, @NonNull String repository, int count) {
		boolean one = count == 1;
		return switch (type) {
			case ARTIFACT_PUBLISHED -> (one ? "Artifact" : count + " artifacts") + " published in " + repository;
			case ARTIFACT_DELETED -> (one ? "Artifact" : count + " artifacts") + " deleted from " + repository;
			case PACKAGE_DELETED -> (one ? "Package" : count + " packages") + " deleted from " + repository;
			case PACKAGE_PROMOTED -> (one ? "Package" : count + " packages") + " promoted to " + repository;
			case PACKAGE_TAGGED -> (one ? "Image" : count + " images") + " tagged in " + repository;
			case REPOSITORY_CREATED -> "Repository " + repository + " created";
			case REPOSITORY_DELETED -> "Repository " + repository + " deleted";
			case INTEGRITY_PROBLEM -> (one ? "Damaged file" : count + " damaged files") + " in " + repository;
			case VULNERABILITY_FOUND -> "New vulnerabilities in " + (one ? "a package" : count + " packages") + " of " + repository;
			default -> type + " in " + repository;
		};
	}
	
	@NonNull
	private static String detail(@NonNull Entry entry) {
		WebhookEvent event = entry.event();
		List<String> parts = new ArrayList<>();
		if (PACKAGE_PROMOTED.equals(event.type())) {
			String verb = "move".equals(NotificationRule.text(event.values(), "mode")) ? "moved" : "copied";
			parts.add(entry.source() == null ? verb : verb + " from " + entry.source());
		} else if (INTEGRITY_PROBLEM.equals(event.type()) && event.details() != null) {
			parts.add(switch (Objects.requireNonNullElse(NotificationRule.text(event.details(), "kind"), "")) {
				case "missing" -> "the content is missing in the storage";
				case "size" -> "the content has the wrong size";
				default -> "the content does not match its digest";
			});
		} else if (VULNERABILITY_FOUND.equals(event.type()) && event.details() != null) {
			List<String> findings = new ArrayList<>();
			List<JsonNode> worstFirst = new ArrayList<>();
			event.details().path("vulnerabilities").forEach(worstFirst::add);
			worstFirst.sort(Comparator.comparingInt((JsonNode finding) -> Severity.byId(finding.path("severity").asString("")).rank()).reversed());
			for (JsonNode finding : worstFirst) {
				JsonNode alias = finding.path("aliases").path(0);
				String id = alias.isMissingNode() ? finding.path("id").asString("") : alias.asString("");
				findings.add(id + " (" + finding.path("severity").asString("") + ")");
			}
			parts.add(String.join(", ", findings.subList(0, Math.min(MAX_ADVISORIES, findings.size())))
				+ (findings.size() > MAX_ADVISORIES ? " and " + (findings.size() - MAX_ADVISORIES) + " more" : ""));
		}
		if (entry.actor() != null) {
			parts.add("by " + entry.actor());
		}
		return clean(String.join(" ", parts));
	}
	
	/**
	 * A mail that lists the events, grouped by what happened and the repository.<br>
	 *
	 * @param entries The events in the order they happened, at least one
	 */
	@NonNull
	public Mail events(@NonNull String username, @NonNull List<Entry> entries) {
		return this.render(username, entries, null);
	}
	
	/**
	 * A mail with sample events, to test a notification.<br>
	 *
	 * @param name The name of the notification
	 */
	@NonNull
	public Mail test(@NonNull String username, @NonNull String name, @NonNull List<Entry> entries) {
		return this.render(username, entries, name);
	}
	
	@NonNull
	private Mail render(@NonNull String username, @NonNull List<Entry> entries, @Nullable String testOf) {
		Map<List<String>, List<Entry>> groups = new LinkedHashMap<>();
		for (Entry entry : entries) {
			groups.computeIfAbsent(List.of(entry.event().type(), Objects.requireNonNullElse(entry.event().repository(), "")), _ -> new ArrayList<>()).add(entry);
		}
		Entry first = entries.getFirst();
		boolean single = groups.size() == 1;
		String repository = clean(first.event().repository());
		String subject = single ? title(first.event().type(), repository, entries.size()) : entries.size() + " new events on LArtifactory";
		if (testOf != null) {
			subject = "Test of your notification " + clean(testOf);
		}
		Mail.Builder builder = Mail.builder(subject, this.baseUrl)
			.preheader(single ? clean(first.event().target()) : String.join(", ", groups.entrySet().stream().limit(3)
				.map(group -> title(group.getKey().getFirst(), clean(group.getKey().getLast()), group.getValue().size())).toList()))
			.greeting(username)
			.paragraph(testOf != null ? "This is a test, the events below are examples and did not happen:" : entries.size() == 1 ? "An event you chose to be notified about happened:" : "Events you chose to be notified about happened:");
		int left = MAX_ENTRIES;
		for (Map.Entry<List<String>, List<Entry>> group : groups.entrySet()) {
			if (left == 0) {
				break;
			}
			List<Entry> shown = group.getValue().subList(0, Math.min(left, group.getValue().size()));
			left -= shown.size();
			builder.items(title(group.getKey().getFirst(), clean(group.getKey().getLast()), group.getValue().size()),
				shown.stream().map(entry -> new Mail.Item(clean(entry.event().target()), detail(entry))).toList());
		}
		if (entries.size() > MAX_ENTRIES) {
			builder.paragraph("And " + (entries.size() - MAX_ENTRIES) + " more.");
		}
		if (this.baseUrl != null) {
			boolean linked = testOf == null && single && !REPOSITORY_DELETED.equals(first.event().type());
			builder.button(linked ? "Open " + repository : "Open LArtifactory", this.baseUrl + "/ui/" + (linked ? "#/repositories/" + repository : ""));
		}
		return builder.paragraph("You can change which events you get a mail about on the notifications page.").build();
	}
	
	/**
	 * An event a user is told about.<br>
	 *
	 * @param actor The user that caused the event, null if unknown
	 * @param source The repository a promoted version came from, null if there is none or the user may not know it
	 */
	public record Entry(@NonNull WebhookEvent event, @Nullable String actor, @Nullable String source) {}
}
