package net.luis.artifactory.auth;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class CredentialCipherTest {
	
	private final Pepper pepper = new Pepper("pepper-for-the-credential-cipher!!!".getBytes(StandardCharsets.UTF_8));
	private final CredentialCipher cipher = CredentialCipher.of(this.pepper);
	
	@Test
	void sealsAndOpens() {
		String sealed = this.cipher.seal("upstream-password");
		assertNotNull(sealed);
		assertFalse(sealed.contains("upstream-password"));
		assertTrue(this.cipher.isSealed(sealed));
		assertEquals("upstream-password", this.cipher.open(sealed));
		assertEquals(sealed, this.cipher.seal(sealed), "a sealed value is not encrypted twice");
	}
	
	@Test
	void plainTextOfEarlierVersionsIsReadAndSealedLater() {
		assertEquals("stored-before", this.cipher.open("stored-before"));
		assertFalse(this.cipher.isSealed("stored-before"));
		assertFalse(this.cipher.isSealed("v1:looks-sealed-but-is-a-password"));
		assertEquals("v1:looks-sealed-but-is-a-password", this.cipher.open(this.cipher.seal("v1:looks-sealed-but-is-a-password")));
	}
	
	@Test
	void emptyValuesStayEmpty() {
		assertNull(this.cipher.seal(null));
		assertEquals("", this.cipher.seal(""));
		assertNull(this.cipher.open(null));
		assertTrue(this.cipher.isSealed(null));
	}
	
	@Test
	void anotherPepperCanNotOpen() {
		String sealed = this.cipher.seal("secret");
		CredentialCipher other = CredentialCipher.of(new Pepper("another-pepper-for-the-cipher-test!!".getBytes(StandardCharsets.UTF_8)));
		assertEquals(sealed, other.open(sealed), "an undecryptable value is returned as it is");
		assertFalse(other.isSealed(sealed));
	}
	
	@Test
	void plainCipherStoresValuesAsTheyAre() {
		CredentialCipher plain = CredentialCipher.plain();
		assertEquals("secret", plain.seal("secret"));
		assertEquals("secret", plain.open("secret"));
		assertTrue(plain.isSealed("secret"));
	}
}
