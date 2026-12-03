package io.adminplatform.extension.gateway;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

public final class VirtualKeyCodec {
    private static final char[] ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789".toCharArray();
    private final SecureRandom random = new SecureRandom();

    public Issued issue() {
        char[] secret = new char[48];
        for (int i = 0; i < secret.length; i++) secret[i] = ALPHABET[random.nextInt(ALPHABET.length)];
        String key = "sk-hub-" + new String(secret);
        return new Issued(key, sha256(key), key.substring(0, 14) + "..." + key.substring(key.length() - 4));
    }

    public static String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception failure) { throw new IllegalStateException(failure); }
    }

    public record Issued(String plaintext, String hash, String masked) {}
}
