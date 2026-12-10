package net.luis.artifactory.settings;

import net.luis.artifactory.repository.RepositoryClass;
import net.luis.artifactory.repository.RepositoryType;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class RepositoryScopeTest {
	
	@Test
	void allIncludesEveryRepository() {
		for (RepositoryClass kind : RepositoryClass.values()) {
			for (RepositoryType type : RepositoryType.values()) {
				assertTrue(RepositoryScope.ALL.includes(type, kind));
			}
			assertTrue(RepositoryScope.ALL.includes(null, kind), "an unknown type is only in a scope of every type");
		}
		assertEquals("repositories", RepositoryScope.ALL.describe());
	}
	
	@Test
	void scopesAreNarrowedByClassAndType() {
		RepositoryScope oci = RepositoryScope.of(RepositoryClass.LOCAL).types(RepositoryType.OCI);
		assertTrue(oci.includes(RepositoryType.OCI, RepositoryClass.LOCAL));
		assertFalse(oci.includes(RepositoryType.OCI, RepositoryClass.REMOTE));
		assertFalse(oci.includes(RepositoryType.OCI, RepositoryClass.VIRTUAL));
		assertFalse(oci.includes(RepositoryType.NPM, RepositoryClass.LOCAL));
		assertFalse(oci.includes(null, RepositoryClass.LOCAL));
		assertEquals("local oci repositories", oci.describe());
		
		RepositoryScope versions = RepositoryScope.of(RepositoryClass.LOCAL).excludingTypes(RepositoryType.GENERIC, RepositoryType.OCI);
		assertTrue(versions.includes(RepositoryType.MAVEN, RepositoryClass.LOCAL));
		assertFalse(versions.includes(RepositoryType.GENERIC, RepositoryClass.LOCAL));
		assertEquals(Set.of(RepositoryType.MAVEN), versions.intersect(RepositoryScope.ALL.types(RepositoryType.MAVEN)).types());
	}
	
	@Test
	void emptyScopesAreRejected() {
		RepositoryScope oci = RepositoryScope.of(RepositoryClass.LOCAL).types(RepositoryType.OCI);
		assertThrows(IllegalArgumentException.class, () -> oci.types(RepositoryType.NPM));
		assertThrows(IllegalArgumentException.class, () -> oci.excludingTypes(RepositoryType.OCI));
		assertThrows(IllegalArgumentException.class, () -> oci.intersect(RepositoryScope.of(RepositoryClass.REMOTE)));
	}
}
