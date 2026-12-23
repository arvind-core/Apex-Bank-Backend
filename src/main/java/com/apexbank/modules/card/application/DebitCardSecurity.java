package com.apexbank.modules.card.application;

import com.apexbank.shared.exception.ApexBankException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class DebitCardSecurity {
    private static final String HMAC = "HmacSHA256";
    private static final byte FORMAT_VERSION = 1;
    private static final int NONCE_BYTES = 12;

    private final SecureRandom random = new SecureRandom();
    private final PasswordEncoder passwords;
    private final SecretKeySpec encryptionKey;
    private final SecretKeySpec fingerprintKey;
    private final SecretKeySpec pinPepper;

    DebitCardSecurity(PasswordEncoder passwords,
                      @Value("${apexbank.card.debit.encryption-key:}") String encryption,
                      @Value("${apexbank.card.debit.fingerprint-key:}") String fingerprint,
                      @Value("${apexbank.card.debit.pin-pepper:}") String pepper) {
        this.passwords = passwords;
        this.encryptionKey = decode(encryption, "AES", "encryption key");
        this.fingerprintKey = decode(fingerprint, HMAC, "fingerprint key");
        this.pinPepper = decode(pepper, HMAC, "PIN pepper");
        if ((encryptionKey != null || fingerprintKey != null || pinPepper != null)
                && (encryptionKey == null || fingerprintKey == null || pinPepper == null
                    || sameKey(encryptionKey, fingerprintKey) || sameKey(encryptionKey, pinPepper)
                    || sameKey(fingerprintKey, pinPepper))) {
            throw new IllegalArgumentException("Debit cards require three distinct, explicitly configured secrets");
        }
    }

    public ProtectedNumber generateNumber(UUID cardId, UUID accountId) {
        return generateNumber("debit-card", cardId, accountId);
    }

    public ProtectedNumber generateCreditCardNumber(UUID cardId, UUID customerId) {
        return generateNumber("credit-card", cardId, customerId);
    }

    private ProtectedNumber generateNumber(String domain, UUID cardId, UUID ownerId) {
        if (encryptionKey == null) {
            throw unavailable();
        }
        // The leading zero identifies the simulation namespace.
        byte[] digits = new byte[16];
        digits[0] = '0';
        for (int index = 1; index < digits.length; index++) {
            digits[index] = (byte) ('0' + random.nextInt(10));
        }
        try {
            byte[] nonce = new byte[NONCE_BYTES];
            random.nextBytes(nonce);
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, encryptionKey, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(numberContext(domain, cardId, ownerId));
            byte[] encrypted = cipher.doFinal(digits);
            byte[] ciphertext = ByteBuffer.allocate(1 + nonce.length + encrypted.length)
                    .put(FORMAT_VERSION).put(nonce).put(encrypted).array();
            byte[] fingerprint = mac(fingerprintKey, "apexbank:" + domain + ":number:v1:", digits);
            return new ProtectedNumber(ciphertext, fingerprint, new String(digits, 12, 4, StandardCharsets.US_ASCII));
        } catch (GeneralSecurityException failure) {
            throw unavailable();
        } finally {
            Arrays.fill(digits, (byte) 0);
        }
    }

    boolean numberAvailable() {
        return encryptionKey != null;
    }

    String restoreNumber(String domain, UUID cardId, UUID ownerId, byte[] ciphertext) {
        if (!numberAvailable() || ciphertext == null || ciphertext.length != 1 + NONCE_BYTES + 16 + 16
                || ciphertext[0] != FORMAT_VERSION) {
            throw CardRevelations.unavailable();
        }
        byte[] digits = null;
        try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, encryptionKey, new GCMParameterSpec(128, ciphertext, 1, NONCE_BYTES));
            cipher.updateAAD(numberContext(domain, cardId, ownerId));
            digits = cipher.doFinal(ciphertext, 1 + NONCE_BYTES, ciphertext.length - 1 - NONCE_BYTES);
            for (byte digit : digits) {
                if (digit < '0' || digit > '9') {
                    throw CardRevelations.unavailable();
                }
            }
            return new String(digits, StandardCharsets.US_ASCII);
        } catch (GeneralSecurityException failure) {
            throw CardRevelations.unavailable();
        } finally {
            if (digits != null) {
                Arrays.fill(digits, (byte) 0);
            }
        }
    }

    static byte[] numberContext(UUID cardId, UUID accountId) {
        return numberContext("debit-card", cardId, accountId);
    }

    private static byte[] numberContext(String domain, UUID cardId, UUID ownerId) {
        return ("apexbank:" + domain + ":aes-gcm:v" + FORMAT_VERSION + ":" + cardId + ":" + ownerId)
                .getBytes(StandardCharsets.US_ASCII);
    }

    public String hashPin(UUID cardId, String pin) {
        return passwords.encode(pinMac("credential:" + cardId, pin));
    }

    public boolean matchesPin(UUID cardId, String pin, String hash) {
        return passwords.matches(pinMac("credential:" + cardId, pin), hash);
    }

    public String pinIntent(UUID cardId, String operation, String pin) {
        return pinMac("intent:" + cardId + ":" + operation, pin);
    }

    private String pinMac(String binding, String pin) {
        return pinMac("debit-card", binding, pin);
    }

    public String hashCreditPin(UUID cardId, String pin) {
        return passwords.encode(pinMac("credit-card", "credential:" + cardId, pin));
    }

    public boolean matchesCreditPin(UUID cardId, String pin, String hash) {
        return passwords.matches(pinMac("credit-card", "credential:" + cardId, pin), hash);
    }

    public String creditPinIntent(UUID cardId, String operation, String pin) {
        return pinMac("credit-card", "intent:" + cardId + ":" + operation, pin);
    }

    private String pinMac(String domain, String binding, String pin) {
        if (pinPepper == null) {
            throw unavailable();
        }
        byte[] digits = pin.getBytes(StandardCharsets.US_ASCII);
        try {
            return HexFormat.of().formatHex(mac(pinPepper, "apexbank:" + domain + ":pin:v1:" + binding + ":", digits));
        } finally {
            Arrays.fill(digits, (byte) 0);
        }
    }

    private static byte[] mac(SecretKeySpec key, String domain, byte[] input) {
        try {
            var mac = Mac.getInstance(HMAC);
            mac.init(key);
            mac.update(domain.getBytes(StandardCharsets.US_ASCII));
            return mac.doFinal(input);
        } catch (GeneralSecurityException failure) {
            throw unavailable();
        }
    }

    private static SecretKeySpec decode(String configured, String algorithm, String label) {
        if (configured.isBlank()) {
            return null;
        }
        byte[] bytes = null;
        try {
            bytes = Base64.getDecoder().decode(configured);
            if (bytes.length == 32 && !MessageDigest.isEqual(bytes, new byte[32])) {
                return new SecretKeySpec(bytes, algorithm);
            }
        } catch (IllegalArgumentException invalid) {
            // The error message must never include the supplied value.
        } finally {
            if (bytes != null) {
                Arrays.fill(bytes, (byte) 0);
            }
        }
        throw new IllegalArgumentException("Debit card " + label + " must be a Base64-encoded nonzero 32-byte secret");
    }

    private static boolean sameKey(SecretKeySpec first, SecretKeySpec second) {
        byte[] left = first.getEncoded();
        byte[] right = second.getEncoded();
        try {
            return MessageDigest.isEqual(left, right);
        } finally {
            Arrays.fill(left, (byte) 0);
            Arrays.fill(right, (byte) 0);
        }
    }

    private static ApexBankException unavailable() {
        return new ApexBankException("DEBIT_CARD_SECURITY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Debit card security is temporarily unavailable.");
    }

    public record ProtectedNumber(byte[] ciphertext, byte[] fingerprint, String lastFour) {
        @Override
        public String toString() {
            return "ProtectedDebitCardNumber[REDACTED]";
        }
    }
}
