package com.apexbank.modules.auth.infrastructure.security.invitation;

import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import static java.nio.charset.StandardCharsets.US_ASCII;

public final class EmployeeInvitationSecrets {
    private static final int SECRET_BYTES = 32;
    private static final String ALGORITHM = "HmacSHA256";
    private static final HexFormat HEX = HexFormat.of();
    private final SecretKeySpec key;
    private final Duration validity;
    private final SecureRandom random;

    public EmployeeInvitationSecrets(byte[] key, Duration validity, SecureRandom random) {
        this.key = new SecretKeySpec(key, ALGORITHM);
        this.validity = validity;
        this.random = random;
    }

    public Duration validity() {
        return validity;
    }

    /** Each placeholder is independently generated and discarded after it is hashed. */
    public String unguessablePlaceholder() {
        byte[] secret = new byte[SECRET_BYTES];
        try {
            random.nextBytes(secret);
            return Base64.getUrlEncoder().withoutPadding().encodeToString(secret);
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    public Issued issue(Binding binding) {
        byte[] secret = new byte[SECRET_BYTES];
        try {
            random.nextBytes(secret);
            return new Issued(Base64.getUrlEncoder().withoutPadding().encodeToString(secret),
                    HEX.formatHex(digest(binding, secret)));
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    public boolean matches(Binding binding, String encodedSecret, String expectedDigest) {
        if (encodedSecret == null || encodedSecret.length() != 43
                || expectedDigest == null || !expectedDigest.matches("[0-9a-f]{64}")) {
            return false;
        }
        byte[] secret;
        try {
            secret = Base64.getUrlDecoder().decode(encodedSecret);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
        try {
            return secret.length == SECRET_BYTES
                    && Base64.getUrlEncoder().withoutPadding().encodeToString(secret).equals(encodedSecret)
                    && MessageDigest.isEqual(HEX.parseHex(expectedDigest), digest(binding, secret));
        } finally {
            Arrays.fill(secret, (byte) 0);
        }
    }

    private byte[] digest(Binding binding, byte[] secret) {
        String scope = RequestFingerprint.builder("APEXBANK_EMPLOYEE_INVITATION_V1")
                .uuid("reference", binding.reference()).uuid("pending", binding.pendingId())
                .uuid("employee", binding.employeeId()).uuid("account", binding.accountId())
                .text("role", binding.role().name()).text("email", binding.email())
                .longValue("revision", binding.revision()).longValue("generation", binding.generation()).build().digest();
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(key);
            mac.update("apexbank:employee-invitation:v1\0".getBytes(US_ASCII));
            mac.update(scope.getBytes(US_ASCII));
            mac.update((byte) 0);
            return mac.doFinal(secret);
        } catch (GeneralSecurityException failure) {
            throw new IllegalStateException("Invitation credential protection unavailable");
        }
    }

    public record Binding(UUID reference, UUID pendingId, UUID employeeId, UUID accountId, UserRole role,
                          String email, long revision, long generation) {
        @Override public String toString() { return "EmployeeInvitationBinding[REDACTED]"; }
    }

    public record Issued(String secret, String digest) {
        @Override public String toString() { return "EmployeeInvitationSecret[REDACTED]"; }
    }
}
