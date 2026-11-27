package net.luis.artifactory.settings;

import net.luis.artifactory.http.HttpError;
import net.luis.artifactory.util.Json;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SettingRegistryTest {
	
	@Test
	void keysAreUnique() {
		SettingRegistry registry = new SettingRegistry();
		registry.register(Setting.flag("feature", "Group", "Label", "Description", true), () -> true);
		assertThrows(IllegalStateException.class, () -> registry.register(Setting.flag("feature", "Group", "Other", "Description", false), () -> true));
	}
	
	@Test
	void changesAreResolvedBeforeAnythingIsWritten() {
		SettingRegistry registry = new SettingRegistry();
		Setting<Long> limit = registry.register(Setting.number("limit", "Group", "Label", "Description", 5L, 1, 10, ""), () -> true);
		Map<String, JsonNode> changes = new LinkedHashMap<>();
		changes.put("limit", Json.parse("7"));
		assertEquals(Map.of(limit, Optional.of("7")), registry.resolve(changes));
		changes.put("limit", Json.parse("5"));
		assertEquals(Map.of(limit, Optional.empty()), registry.resolve(changes), "the default value is stored as the default");
		changes.put("limit", Json.parse("null"));
		assertEquals(Map.of(limit, Optional.empty()), registry.resolve(changes));
		changes.put("unknown", Json.parse("1"));
		assertEquals(400, assertThrows(HttpError.class, () -> registry.resolve(changes)).status());
		changes.remove("unknown");
		changes.put("limit", Json.parse("11"));
		assertEquals(400, assertThrows(HttpError.class, () -> registry.resolve(changes)).status());
	}
	
	@Test
	void unavailableSettingsCanNotBeChanged() {
		SettingRegistry registry = new SettingRegistry();
		AtomicBoolean enabled = new AtomicBoolean();
		Setting<Boolean> setting = registry.register(Setting.flag("jobs.check.enabled", "Check", "Label", "Description", false), enabled::get);
		assertEquals(List.of(), registry.available());
		assertEquals(List.of(setting), registry.all());
		assertEquals(400, assertThrows(HttpError.class, () -> registry.resolve(Map.of("jobs.check.enabled", Json.parse("true")))).status());
		enabled.set(true);
		assertEquals(List.of(setting), registry.available());
		assertEquals(Map.of(setting, Optional.of("true")), registry.resolve(Map.of("jobs.check.enabled", Json.parse("true"))));
	}
}
