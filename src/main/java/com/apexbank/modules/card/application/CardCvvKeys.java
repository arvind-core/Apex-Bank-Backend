package com.apexbank.modules.card.application;

import com.apexbank.shared.security.AuthHttpActivation;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
class CardCvvKeys {
    private static final String HMAC = "HmacSHA256";
    private static final byte[] DOMAIN = "apexbank:simulation:card-cvv".getBytes(StandardCharsets.US_ASCII);
    private static final int OUTPUT_RANGE = 1000;
    private static final int ACCEPT_BELOW = 65536 / OUTPUT_RANGE * OUTPUT_RANGE;
    private static final int LEGACY_VERSION = 1;
    private static final List<String> OTHER_SECRETS = List.of(
            "apexbank.card.debit.encryption-key", "apexbank.card.debit.fingerprint-key",
            "apexbank.card.debit.pin-pepper", "apexbank.upi.pin.pepper",
            "apexbank.auth.jwt.access-signing-key", "apexbank.auth.jwt.refresh-signing-key",
            "apexbank.auth.otp.hmac-key", "apexbank.auth.otp.rate-limit.hmac-key",
            "apexbank.auth.login.rate-limit.hmac-key", "apexbank.auth.session.rate-limit.hmac-key");

    private final Map<Integer, SecretKeySpec> keys;
    private final int activeVersion;

    CardCvvKeys(Environment environment) {
        var configured = AuthHttpActivation.cardCvvReveal(environment) ? load(environment) : Map.<Integer, SecretKeySpec>of();
        keys = configured;
        activeVersion = keys.isEmpty() ? LEGACY_VERSION : version(environment.getProperty("apexbank.card.cvv-reveal.active-key-version"));
    }

    int issuanceVersion() {
        return activeVersion;
    }

    boolean available(int version) {
        return keys.containsKey(version);
    }

    String derive(int version, boolean credit, UUID cardId, Instant expiresAt) {
        var key = keys.get(version);
        if (key == null) {
            throw CardRevelations.unavailable();
        }
        // Domain, format version, card class, UUID, epoch seconds, nanos, and rejection counter.
        var input = ByteBuffer.allocate(DOMAIN.length + 2 + 16 + Long.BYTES + 2 * Integer.BYTES)
                .put(DOMAIN).put((byte) 1).put((byte) (credit ? 2 : 1))
                .putLong(cardId.getMostSignificantBits()).putLong(cardId.getLeastSignificantBits())
                .putLong(expiresAt.getEpochSecond()).putInt(expiresAt.getNano());
        try {
            var mac = Mac.getInstance(HMAC);
            mac.init(key);
            for (int counter = 0; counter >= 0; counter++) {
                input.putInt(input.capacity() - Integer.BYTES, counter);
                byte[] sample = mac.doFinal(input.array());
                try {
                    for (int index = 0; index < sample.length; index += 2) {
                        int value = (Byte.toUnsignedInt(sample[index]) << 8) | Byte.toUnsignedInt(sample[index + 1]);
                        if (value < ACCEPT_BELOW) {
                            int digits = value % OUTPUT_RANGE;
                            char[] decimal = {(char) ('0' + digits / 100), (char) ('0' + digits / 10 % 10),
                                    (char) ('0' + digits % 10)};
                            try {
                                return new String(decimal);
                            } finally {
                                Arrays.fill(decimal, '\0');
                            }
                        }
                    }
                } finally {
                    Arrays.fill(sample, (byte) 0);
                }
            }
        } catch (GeneralSecurityException failure) {
            throw CardRevelations.unavailable();
        }
        throw CardRevelations.unavailable();
    }

    private static Map<Integer, SecretKeySpec> load(Environment environment) {
        var parsed = new HashMap<Integer, SecretKeySpec>();
        try {
            var decoder = Base64.getDecoder();
            for (String entry : environment.getProperty("apexbank.card.cvv-reveal.derivation-keys", "").split(",", -1)) {
                String[] pair = entry.split(":", 2);
                if (pair.length != 2 || parsed.containsKey(version(pair[0]))) {
                    return Map.of();
                }
                byte[] secret = decoder.decode(pair[1]);
                try {
                    if (secret.length != 32 || Arrays.equals(secret, new byte[32])
                            || !Base64.getEncoder().encodeToString(secret).equals(pair[1])
                            || OTHER_SECRETS.stream().anyMatch(property -> matches(secret, environment.getProperty(property, "")))
                            || parsed.values().stream().anyMatch(previous -> matches(secret, previous.getEncoded()))) {
                        return Map.of();
                    }
                    parsed.put(version(pair[0]), new SecretKeySpec(secret, HMAC));
                } finally {
                    Arrays.fill(secret, (byte) 0);
                }
            }
            int active = version(environment.getProperty("apexbank.card.cvv-reveal.active-key-version"));
            return parsed.containsKey(active) ? Map.copyOf(parsed) : Map.of();
        } catch (IllegalArgumentException invalid) {
            return Map.of();
        }
    }

    private static int version(String value) {
        if (value == null || !value.matches("[1-9][0-9]{0,9}")) {
            throw new IllegalArgumentException("Invalid CVV key version");
        }
        return Integer.parseInt(value);
    }

    private static boolean matches(byte[] secret, String configured) {
        try {
            return matches(secret, Base64.getDecoder().decode(configured));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean matches(byte[] secret, byte[] other) {
        try {
            return MessageDigest.isEqual(secret, other);
        } finally {
            Arrays.fill(other, (byte) 0);
        }
    }
}
