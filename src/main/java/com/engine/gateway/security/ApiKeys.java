package com.engine.gateway.security;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Generation and hashing of client credentials. Keys are shown to the operator once at
 * creation; the database holds only their SHA-256 digest. A high-entropy random key does
 * not need a slow password hash: a digest lookup is constant-cost on the request path.
 */
public final class ApiKeys {

    public static final String KEY_PREFIX = "eng_";
    private static final String ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();

    private ApiKeys() { }

    /** A new secret key: "eng_" followed by 40 base62 characters (~238 bits). */
    public static String newKey() {
        return KEY_PREFIX + random(40);
    }

    /** A new public client identifier. */
    public static String newClientId() {
        return "cl_" + random(12);
    }

    public static String hash(String key) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(key.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /** First characters of a key, stored so operators can tell keys apart. */
    public static String displayPrefix(String key) {
        return key.substring(0, Math.min(key.length(), KEY_PREFIX.length() + 6));
    }

    public static boolean looksLikeKey(String value) {
        return value != null && value.startsWith(KEY_PREFIX) && value.length() > KEY_PREFIX.length() + 8
                && value.length() <= 128;
    }

    /** Constant-time string comparison for secrets. */
    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String random(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(ALPHABET.charAt(RANDOM.nextInt(ALPHABET.length())));
        }
        return sb.toString();
    }
}
