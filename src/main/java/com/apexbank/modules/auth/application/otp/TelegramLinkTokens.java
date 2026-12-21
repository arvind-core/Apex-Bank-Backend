package com.apexbank.modules.auth.application.otp;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

final class TelegramLinkTokens {
    private static final Pattern TOKEN = Pattern.compile("BANK_[A-Za-z0-9_-]{43}_TG");
    private static final SecureRandom RANDOM = new SecureRandom();

    private TelegramLinkTokens() {}

    static String generate() {
        byte[] random = new byte[32];
        RANDOM.nextBytes(random);
        return "BANK_" + Base64.getUrlEncoder().withoutPadding().encodeToString(random) + "_TG";
    }

    static boolean valid(String token) {
        return token != null && TOKEN.matcher(token).matches();
    }

    static String hash(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
}
