package net.luis.artifactory.settings;

import net.luis.artifactory.util.Json;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SettingTest {
	
	@Test
	void keysAreLowercaseWordsSeparatedByDotsOrDashes() {
		assertDoesNotThrow(() -> Setting.flag("jobs.integrity-check.enabled", "Jobs", "Label", "Description", true));
		assertThrows(IllegalArgumentException.class, () -> Setting.flag("Jobs.Enabled", "Jobs", "Label", "Description", true));
		assertThrows(IllegalArgumentException.class, () -> Setting.flag("jobs..enabled", "Jobs", "Label", "Description", true));
		assertThrows(IllegalArgumentException.class, () -> Setting.flag("a".repeat(Setting.MAX_KEY_LENGTH + 1), "Jobs", "Label", "Description", true));
	}
	
	@Test
	void defaultValuesMustFitTheType() {
		assertThrows(IllegalArgumentException.class, () -> Setting.number("limit", "Group", "Label", "Description", 0L, 1, 10, ""));
		assertThrows(IllegalArgumentException.class, () -> Setting.choice("mode", "Group", "Label", "Description", "other", List.of("fast", "safe")));
	}
	
	@Test
	void flagsAreReadFromJsonBooleansOnly() {
		Setting<Boolean> setting = Setting.flag("feature", "Group", "Label", "Description", false);
		assertTrue(setting.type().read(Json.parse("true")));
		assertThrows(IllegalArgumentException.class, () -> setting.type().read(Json.parse("\"true\"")));
		assertThrows(IllegalArgumentException.class, () -> setting.type().read(Json.parse("1")));
	}
	
	@Test
	void numbersAreWholeAndWithinTheirRange() {
		Setting<Long> setting = Setting.number("limit", "Group", "Label", "Description", 5L, 1, 10, "minutes");
		assertEquals(10, setting.type().read(Json.parse("10")));
		assertThrows(IllegalArgumentException.class, () -> setting.type().read(Json.parse("11")));
		assertThrows(IllegalArgumentException.class, () -> setting.type().read(Json.parse("0")));
		assertThrows(IllegalArgumentException.class, () -> setting.type().read(Json.parse("1.5")));
		assertThrows(IllegalArgumentException.class, () -> setting.type().read(Json.parse("\"5\"")));
	}
	
	@Test
	void choicesAndTextsAreValidated() {
		Setting<String> choice = Setting.choice("mode", "Group", "Label", "Description", "fast", List.of("fast", "safe"));
		assertEquals("safe", choice.type().read(Json.parse("\"safe\"")));
		assertThrows(IllegalArgumentException.class, () -> choice.type().read(Json.parse("\"other\"")));
		Setting<String> text = Setting.text("name", "Group", "Label", "Description", null, 4);
		assertEquals("abcd", text.type().read(Json.parse("\" abcd \"")));
		assertThrows(IllegalArgumentException.class, () -> text.type().read(Json.parse("\"abcde\"")));
	}
	
	@Test
	void textsCanBeCheckedFurther() {
		Setting<String> text = Setting.text("patterns", "Group", "Label", "Description", null, 20, value -> {
			if (value.contains(" ")) {
				throw new IllegalArgumentException("must not contain spaces");
			}
			return value;
		});
		assertEquals("1.*,2.*", text.type().read(Json.parse("\" 1.*,2.* \"")));
		assertEquals("must not contain spaces", assertThrows(IllegalArgumentException.class, () -> text.type().read(Json.parse("\"1.* 2.*\""))).getMessage());
		assertEquals("1.*", text.valueOf("1.*"));
		assertNull(text.valueOf("1 2"), "a stored value that fails the check falls back to the default");
	}
	
	@Test
	void storedValuesFallBackToTheDefault() {
		Setting<Long> setting = Setting.number("limit", "Group", "Label", "Description", 5L, 1, 10, "");
		assertEquals(5, setting.valueOf(null));
		assertEquals(7, setting.valueOf("7"));
		assertEquals(5, setting.valueOf("not a number"));
		assertEquals(5, setting.valueOf("100"), "a value outside a narrowed range is ignored");
		assertNull(Setting.number("quota", "Group", "Label", "Description", null, 1, 10, "bytes").valueOf(null));
		assertEquals("7", setting.format(7L));
	}
	
	@Test
	void changesAreDescribedForTheAuditLog() {
		Setting<Boolean> first = Setting.flag("first", "Group", "Label", "Description", true);
		Setting<Long> second = Setting.number("second", "Group", "Label", "Description", null, 1, 10, "");
		List<SettingChange> changes = List.of(new SettingChange(first, null, "false"), new SettingChange(second, "3", null));
		assertEquals("first: default -> false, second: 3 -> default", SettingChange.describe(changes));
		assertEquals("first,second", SettingChange.keys(changes));
	}
}
