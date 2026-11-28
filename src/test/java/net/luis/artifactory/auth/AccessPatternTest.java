package net.luis.artifactory.auth;

import net.luis.artifactory.repository.RepositoryType;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class AccessPatternTest {
	
	private static boolean matches(RepositoryType type, String pattern, String subject) {
		return AccessPattern.compile(type, pattern).matches(subject);
	}
	
	@Test
	void singleStarDoesNotCrossSlashes() {
		assertTrue(matches(RepositoryType.GENERIC, "team/*.zip", "team/app.zip"));
		assertFalse(matches(RepositoryType.GENERIC, "team/*.zip", "team/sub/app.zip"));
		assertTrue(matches(RepositoryType.GENERIC, "team/?.zip", "team/a.zip"));
		assertFalse(matches(RepositoryType.GENERIC, "team/?.zip", "team/ab.zip"));
	}
	
	@Test
	void doubleStarCrossesSlashesAndMatchesTheFolderItself() {
		assertTrue(matches(RepositoryType.GENERIC, "team/**", "team/a/b/c.txt"));
		assertTrue(matches(RepositoryType.GENERIC, "team/**", "team"));
		assertFalse(matches(RepositoryType.GENERIC, "team/**", "teamwork/a.txt"));
		assertTrue(matches(RepositoryType.GENERIC, "**/*.txt", "a.txt"));
		assertTrue(matches(RepositoryType.GENERIC, "**/*.txt", "a/b/c.txt"));
		assertTrue(matches(RepositoryType.GENERIC, "a/**/b", "a/b"));
		assertTrue(matches(RepositoryType.GENERIC, "a/**/b", "a/x/y/b"));
		assertFalse(matches(RepositoryType.GENERIC, "a/**/b", "a/x/bb"));
		assertTrue(matches(RepositoryType.GENERIC, "**", "anything/at/all"));
	}
	
	@Test
	void regexCharactersMatchLiterally() {
		assertTrue(matches(RepositoryType.GENERIC, "a.b+(c)/[x]", "a.b+(c)/[x]"));
		assertFalse(matches(RepositoryType.GENERIC, "a.b", "aXb"));
		assertFalse(matches(RepositoryType.GENERIC, "team", "team/a.txt"));
	}
	
	@Test
	void mavenGroupShorthandCoversEverythingBelowTheGroup() {
		assertTrue(matches(RepositoryType.MAVEN, "com.example", "com/example/lib/1.0/lib-1.0.jar"));
		assertTrue(matches(RepositoryType.MAVEN, "com.example.*", "com/example/lib/1.0/lib-1.0.jar"));
		assertTrue(matches(RepositoryType.MAVEN, "com.example", "com/example/lib/maven-metadata.xml"));
		assertFalse(matches(RepositoryType.MAVEN, "com.example", "com/examples/lib/1.0/lib-1.0.jar"));
		assertTrue(matches(RepositoryType.MAVEN, "com.example:lib-*", "com/example/lib-core/1.0/lib-core-1.0.jar"));
		assertFalse(matches(RepositoryType.MAVEN, "com.example:lib-*", "com/example/other/1.0/other-1.0.jar"));
		// Dots in the artifact id stay dots
		assertTrue(matches(RepositoryType.MAVEN, "com.example:lib.core", "com/example/lib.core/1.0/lib.core-1.0.jar"));
		assertTrue(matches(RepositoryType.MAVEN, "com/example/**", "com/example/lib/1.0/lib-1.0.pom"));
	}
	
	@Test
	void mavenChecksumsHaveTheSubjectOfTheirFile() {
		assertTrue(matches(RepositoryType.MAVEN, "**/*.jar", "com/example/lib/1.0/lib-1.0.jar.sha1"));
		assertTrue(matches(RepositoryType.MAVEN, "**/*.jar", "com/example/lib/1.0/lib-1.0.jar.SHA256"));
		assertFalse(matches(RepositoryType.MAVEN, "**/*.jar", "com/example/lib/1.0/lib-1.0.pom.sha1"));
		// A generic repository stores checksum files like any other file
		assertFalse(matches(RepositoryType.GENERIC, "**/*.jar", "lib.jar.sha1"));
	}
	
	@Test
	void namesAreNormalizedPerType() {
		assertTrue(matches(RepositoryType.NPM, "@scope/*", "@scope/pkg"));
		assertFalse(matches(RepositoryType.NPM, "@scope/*", "@other/pkg"));
		assertFalse(matches(RepositoryType.NPM, "*", "@scope/pkg"));
		assertTrue(matches(RepositoryType.NPM, "*", "unscoped"));
		assertTrue(matches(RepositoryType.PYPI, "Acme_*", "acme-tools"));
		assertTrue(matches(RepositoryType.PYPI, "acme-*", "Acme.Tools"));
		assertTrue(matches(RepositoryType.NUGET, "Acme.*", "acme.core"));
		assertTrue(matches(RepositoryType.CARGO, "acme_*", "acme-core"));
		assertTrue(matches(RepositoryType.CARGO, "acme-*", "acme_core"));
		assertTrue(matches(RepositoryType.DEBIAN, "libacme*", "libacme-dev"));
		assertTrue(matches(RepositoryType.OCI, "team/*", "team/app"));
		assertFalse(matches(RepositoryType.OCI, "team/*", "team/sub/app"));
		assertTrue(matches(RepositoryType.OCI, "team/**", "team/sub/app"));
		assertTrue(matches(RepositoryType.GO, "example.com/team/**", "example.com/team/lib/v2"));
		assertTrue(matches(RepositoryType.GO, "example.com/team/**", "example.com/team"));
		assertFalse(matches(RepositoryType.GO, "example.com/team/*", "example.com/team/lib/v2"));
		assertFalse(matches(RepositoryType.GO, "github.com/azure/**", "github.com/Azure/sdk"), "go module paths are case sensitive");
	}
	
	@Test
	void mayMatchBelowAFolder() {
		AccessPattern pattern = AccessPattern.compile(RepositoryType.MAVEN, "com/example/lib/1.*/**");
		assertTrue(pattern.mayMatchBelow(""));
		assertTrue(pattern.mayMatchBelow("com/"));
		assertTrue(pattern.mayMatchBelow("com/example/lib/"));
		assertTrue(pattern.mayMatchBelow("com/example/lib/1.0/"));
		assertFalse(pattern.mayMatchBelow("com/example/lib/2.0/"));
		assertFalse(pattern.mayMatchBelow("org/"));
		assertTrue(AccessPattern.compile(RepositoryType.GENERIC, "**/*.txt").mayMatchBelow("any/folder/"));
	}
	
	@Test
	void mavenFolderOfAPackage() {
		assertEquals("com/example/lib", AccessPattern.mavenFolder("com.example:lib"));
		assertEquals("com/example/lib.core", AccessPattern.mavenFolder("com.example:lib.core"));
	}
	
	@Test
	void validatesPatterns() {
		assertEquals("", AccessPattern.validate(null));
		assertEquals("", AccessPattern.validate("  "));
		assertEquals("team/**", AccessPattern.validate(" team/** "));
		assertThrows(IllegalArgumentException.class, () -> AccessPattern.validate("/team/**"));
		assertThrows(IllegalArgumentException.class, () -> AccessPattern.validate("a b"));
		assertThrows(IllegalArgumentException.class, () -> AccessPattern.validate("a\\b"));
		assertThrows(IllegalArgumentException.class, () -> AccessPattern.validate("x".repeat(AccessPattern.MAX_LENGTH + 1)));
	}
}
