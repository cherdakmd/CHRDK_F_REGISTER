package ru.cherdakmd.chrdkregister;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

/** Website KDF is separate from the existing game-password implementation. */
class WebsitePasswordHasherTest {
    @Test void saltedHashesVerifyOnlyExactWebsitePassword() {
        String password="unique-site-password-987";
        String first=WebsitePasswordHasher.hash(password),second=WebsitePasswordHasher.hash(password);
        assertNotEquals(first,second); assertFalse(first.contains(password));
        assertTrue(first.startsWith("website_pbkdf2_sha256$600000$"));
        assertTrue(WebsitePasswordHasher.verify(password,first));
        assertTrue(WebsitePasswordHasher.verify(password,second));
        assertFalse(WebsitePasswordHasher.verify("wrong-site-password",first));
        assertFalse(PasswordHasher.verify(password,first));
        assertFalse(WebsitePasswordHasher.verify(password,PasswordHasher.hash(password)));
    }
    @Test void rejectsInvalidLengthAndMalformedOrDowngradedRecords() {
        assertThrows(IllegalArgumentException.class,() -> WebsitePasswordHasher.hash("too-short"));
        assertThrows(IllegalArgumentException.class,() -> WebsitePasswordHasher.hash("x".repeat(129)));
        String hash=WebsitePasswordHasher.hash("unique-site-password-987");
        assertFalse(WebsitePasswordHasher.verify("x",hash));
        assertFalse(WebsitePasswordHasher.verify("x".repeat(129),hash));
        assertFalse(WebsitePasswordHasher.verify("unique-site-password-987",hash.replace("$600000$","$1000$")));
        assertFalse(WebsitePasswordHasher.verify("unique-site-password-987",hash+"$extra"));
        assertFalse(WebsitePasswordHasher.verify("unique-site-password-987",hash.replace("website_", "")));
        assertFalse(WebsitePasswordHasher.verify("unique-site-password-987",null));
    }
    @Test void supportsLongAndUnicodeWebsitePasswordsWithoutNormalizing() {
        String password="Сайт-пароль-987654321";
        String hash=WebsitePasswordHasher.hash(password);
        assertTrue(WebsitePasswordHasher.verify(password,hash));
        assertFalse(WebsitePasswordHasher.verify(password+"x",hash));
        String longPass="x".repeat(128);
        assertTrue(WebsitePasswordHasher.verify(longPass,WebsitePasswordHasher.hash(longPass)));
    }
}
