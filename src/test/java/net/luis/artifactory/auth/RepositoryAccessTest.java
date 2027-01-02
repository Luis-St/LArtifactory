package net.luis.artifactory.auth;

import net.luis.artifactory.database.entity.FileEntity;
import net.luis.artifactory.database.entity.GrantEntity;
import net.luis.artifactory.database.entity.RepositoryEntity;
import net.luis.artifactory.http.HttpError;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class RepositoryAccessTest {
	
	private static final Principal USER = new Principal("dev", false, null);
	
	private static RepositoryEntity repository(String name, String type, boolean publicRead) {
		return new RepositoryEntity(name, name, type, null, publicRead, false, Instant.now(), null);
	}
	
	private static GrantEntity grant(String repository, String pattern, AccessLevel level) {
		return new GrantEntity(repository, GrantEntity.USER, "dev", pattern, level.name());
	}
	
	private static FileEntity file(String repository, String path, String packageName) {
		return new FileEntity(repository, path, packageName, null, 1, "", "", "", "", "", null, Instant.now(), null);
	}
	
	@Test
	void levelIsTheHighestOfAllGrantsOfTheRepository() {
		AccessResolver resolver = new AccessResolver(USER, List.of(grant("*", "", AccessLevel.READ), grant("npm", "", AccessLevel.WRITE), grant("other", "", AccessLevel.DELETE)));
		RepositoryAccess access = resolver.access(repository("npm", "npm", false));
		assertEquals(AccessLevel.WRITE, access.level());
		assertTrue(access.allows(AccessLevel.WRITE));
		assertFalse(access.allows(AccessLevel.DELETE));
		assertFalse(access.isRestricted(AccessLevel.READ));
	}
	
	@Test
	void patternGrantsOnlyCoverMatchingSubjects() {
		AccessResolver resolver = new AccessResolver(USER, List.of(grant("npm", "@team/*", AccessLevel.WRITE)));
		RepositoryAccess access = resolver.access(repository("npm", "npm", false));
		assertNull(access.level());
		assertEquals(AccessLevel.WRITE, access.maxLevel());
		assertTrue(access.isRestricted(AccessLevel.READ));
		assertTrue(access.allows(AccessLevel.WRITE, "@team/app"));
		assertTrue(access.allows(AccessLevel.READ, "@team/app"));
		assertFalse(access.allows(AccessLevel.DELETE, "@team/app"));
		assertFalse(access.allows(AccessLevel.READ, "@other/app"));
		assertFalse(access.allows(AccessLevel.READ, null), "content without a package needs the whole repository");
		assertTrue(access.allowsFile(AccessLevel.READ, file("npm", "@team/app/-/app-1.0.0.tgz", "@team/app")));
		assertFalse(access.allowsFile(AccessLevel.READ, file("npm", "@other/app/-/app-1.0.0.tgz", "@other/app")));
	}
	
	@Test
	void tokensCapPatternGrants() {
		AccessResolver resolver = new AccessResolver(new Principal("dev", false, AccessLevel.READ), List.of(grant("npm", "@team/*", AccessLevel.DELETE), grant("npm", "", AccessLevel.WRITE)));
		RepositoryAccess access = resolver.access(repository("npm", "npm", false));
		assertEquals(AccessLevel.READ, access.level());
		assertEquals(AccessLevel.READ, access.maxLevel());
		assertFalse(access.allows(AccessLevel.WRITE, "@team/app"));
	}
	
	@Test
	void administratorsHaveEverythingCappedByTheirToken() {
		RepositoryAccess admin = new AccessResolver(new Principal("admin", true, null), List.of()).access(repository("npm", "npm", false));
		assertTrue(admin.allows(AccessLevel.DELETE));
		RepositoryAccess token = new AccessResolver(new Principal("admin", true, AccessLevel.WRITE), List.of()).access(repository("npm", "npm", false));
		assertTrue(token.allows(AccessLevel.WRITE));
		assertFalse(token.allows(AccessLevel.DELETE, "anything"));
	}
	
	@Test
	void publicRepositoriesAreReadableByEveryone() {
		RepositoryAccess anonymous = new AccessResolver(null, List.of()).access(repository("public", "generic", true));
		assertTrue(anonymous.allows(AccessLevel.READ));
		assertFalse(anonymous.allowsAny(AccessLevel.WRITE));
		RepositoryAccess restricted = new AccessResolver(USER, List.of(grant("public", "team/**", AccessLevel.WRITE))).access(repository("public", "generic", true));
		assertTrue(restricted.allows(AccessLevel.READ, "elsewhere/file.txt"));
		assertTrue(restricted.allows(AccessLevel.WRITE, "team/file.txt"));
		assertFalse(restricted.allows(AccessLevel.WRITE, "elsewhere/file.txt"));
	}
	
	@Test
	void mavenPackagesAndVersionsAreCoveredByTheirFolder() {
		RepositoryAccess access = new AccessResolver(USER, List.of(grant("maven", "com/example/lib/1.*/**", AccessLevel.READ))).access(repository("maven", "maven", false));
		assertTrue(access.allowsPackage(AccessLevel.READ, "com.example:lib"));
		assertTrue(access.allowsVersion(AccessLevel.READ, "com.example:lib", "1.0"));
		assertFalse(access.allowsVersion(AccessLevel.READ, "com.example:lib", "2.0"));
		assertFalse(access.allowsPackage(AccessLevel.READ, "com.example:other"));
		assertTrue(access.allowsFile(AccessLevel.READ, file("maven", "com/example/lib/1.0/lib-1.0.jar", "com.example:lib")));
		assertFalse(access.allowsFile(AccessLevel.READ, file("maven", "com/example/lib/2.0/lib-2.0.jar", "com.example:lib")));
	}
	
	@Test
	void deniedLookupsLookLikeMissingContent() {
		RepositoryAccess access = new AccessResolver(USER, List.of(grant("pypi", "acme-*", AccessLevel.READ))).access(repository("pypi", "pypi", false));
		assertDoesNotThrow(() -> access.requireFound(AccessLevel.READ, "acme-tools", HttpError::notFound));
		assertEquals(404, assertThrows(HttpError.class, () -> access.requireFound(AccessLevel.READ, "other", HttpError::notFound)).status());
		assertEquals(403, assertThrows(HttpError.class, () -> access.requireFound(AccessLevel.DELETE, "acme-tools", HttpError::notFound)).status());
	}
}
