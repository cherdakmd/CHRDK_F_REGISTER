package ru.cherdakmd.chrdkregister;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Separate website-password KDF. Does not read, write or verify game passwords.
 * Call off the server/game thread and only behind a bounded admission gate.
 */
final class WebsitePasswordHasher {
    private static final String PREFIX="website_pbkdf2_sha256";
    private static final int ITERATIONS=600_000, SALT_BYTES=16, KEY_BYTES=32;
    private static final Base64.Encoder ENCODER=Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder DECODER=Base64.getUrlDecoder();
    private static final SecureRandom RANDOM=new SecureRandom();
    private WebsitePasswordHasher() { }

    static boolean validPassword(String password) { return password!=null && password.length()>=12 && password.length()<=128; }
    static String hash(String password) {
        if (!validPassword(password)) throw new IllegalArgumentException("Invalid website password length");
        byte[] salt=new byte[SALT_BYTES]; RANDOM.nextBytes(salt);
        byte[] output=derive(password,salt);
        try { return PREFIX+"$"+ITERATIONS+"$"+ENCODER.encodeToString(salt)+"$"+ENCODER.encodeToString(output); }
        finally { Arrays.fill(salt,(byte)0); Arrays.fill(output,(byte)0); }
    }
    static boolean verify(String password,String stored) {
        if (!validPassword(password) || stored==null || stored.length()>200) return false;
        String[] parts=stored.split("\\$",-1);
        if (parts.length!=4 || !PREFIX.equals(parts[0]) || !Integer.toString(ITERATIONS).equals(parts[1])
                || !parts[2].matches("[A-Za-z0-9_-]{22}") || !parts[3].matches("[A-Za-z0-9_-]{43}")) return false;
        byte[] salt=null,expected=null,actual=null;
        try {
            salt=DECODER.decode(parts[2]); expected=DECODER.decode(parts[3]);
            if (salt.length!=SALT_BYTES || expected.length!=KEY_BYTES
                    || !ENCODER.encodeToString(salt).equals(parts[2]) || !ENCODER.encodeToString(expected).equals(parts[3])) return false;
            actual=derive(password,salt);
            return MessageDigest.isEqual(expected,actual);
        } catch (IllegalArgumentException invalid) { return false; }
        finally {
            if (salt!=null) Arrays.fill(salt,(byte)0);
            if (expected!=null) Arrays.fill(expected,(byte)0);
            if (actual!=null) Arrays.fill(actual,(byte)0);
        }
    }
    private static byte[] derive(String password,byte[] salt) {
        char[] chars=password.toCharArray(); PBEKeySpec spec=new PBEKeySpec(chars,salt,ITERATIONS,KEY_BYTES*8);
        Arrays.fill(chars,'\0');
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
        catch (GeneralSecurityException unavailable) { throw new IllegalStateException("Website KDF unavailable",unavailable); }
        finally { spec.clearPassword(); }
    }
}
