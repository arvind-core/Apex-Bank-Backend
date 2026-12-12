package com.apexbank.modules.auth.infrastructure.security.otp;

import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import com.apexbank.modules.auth.domain.otp.OtpCodeLength;

public final class HmacOtpCodeHasher {

    private static final String ALGORITHM = "HmacSHA256";

    private static final String MESSAGE_PREFIX = "apexbank:otp:v1";

    private static final int KEY_LENGTH_BYTES = 32;

    private static final int VERIFIER_LENGTH_BYTES = 32;

    private static final HexFormat HEX = HexFormat.of();

    private static final Pattern NUMERIC_CODE = Pattern.compile("[0-9]+");

    private static final Pattern ENCODED_VERIFIER = Pattern.compile("[0-9a-f]{64}");

    private final SecretKeySpec secretKey;

    private final SecureRandom secureRandom;

    public HmacOtpCodeHasher(
            byte[] secretKey,
            SecureRandom secureRandom
    ) {
        if (secretKey == null
                || secretKey.length != KEY_LENGTH_BYTES
                || Arrays.equals(
                secretKey,
                new byte[KEY_LENGTH_BYTES]
        )) {
            throw new IllegalArgumentException(
                    "Invalid OTP HMAC secret key"
            );
        }

        if (secureRandom == null) {
            throw new IllegalArgumentException(
                    "Secure random source is required"
            );
        }

        this.secretKey = new SecretKeySpec(
                secretKey,
                ALGORITHM
        );

        this.secureRandom = secureRandom;
    }

    public String hash(
            UUID challengeReference,
            OtpPurpose purpose,
            String code
    ) {
        if (!isValidInput(
                challengeReference,
                purpose,
                code
        )) {
            throw new IllegalArgumentException(
                    "Invalid OTP hashing input"
            );
        }

        return HEX.formatHex(
                computeDigest(
                        challengeReference,
                        purpose,
                        code
                )
        );
    }

    public boolean matches(
            UUID challengeReference,
            OtpPurpose purpose,
            String code,
            String expectedHash
    ) {
        if (!isValidInput(
                challengeReference,
                purpose,
                code
        ) || !isValidVerifier(expectedHash)) {
            return false;
        }

        byte[] expectedDigest =
                HEX.parseHex(expectedHash);

        byte[] actualDigest = computeDigest(
                challengeReference,
                purpose,
                code
        );

        return MessageDigest.isEqual(
                expectedDigest,
                actualDigest
        );
    }

    public String bindPasswordChange(UUID challenge, UUID owner, long revision, String newPassword) {
        return HEX.formatHex(passwordChangeDigest(challenge, owner, revision, newPassword));
    }

    public boolean matchesPasswordChange(UUID challenge, UUID owner, long revision, String newPassword,
                                         String binding) {
        return isValidVerifier(binding) && MessageDigest.isEqual(HEX.parseHex(binding),
                passwordChangeDigest(challenge, owner, revision, newPassword));
    }

    private byte[] passwordChangeDigest(UUID challenge, UUID owner, long revision, String newPassword) {
        return computeMac("apexbank:password-change:v1\0" + challenge + "\0" + owner
                + "\0" + revision + "\0" + newPassword);
    }

    public String bindEmployeePasswordChange(String subject, String newPassword) {
        return HEX.formatHex(employeePasswordChangeDigest(subject, newPassword));
    }

    public boolean matchesEmployeePasswordChange(String subject, String newPassword, String binding) {
        return isValidVerifier(binding) && MessageDigest.isEqual(HEX.parseHex(binding),
                employeePasswordChangeDigest(subject, newPassword));
    }

    private byte[] employeePasswordChangeDigest(String subject, String newPassword) {
        return computeMac("apexbank:employee-password-change:v1\0" + subject + "\0" + newPassword);
    }

    public String bindEmailChange(String authorization) {
        return HEX.formatHex(computeMac("apexbank:customer-email-change:v1\0" + authorization));
    }

    public boolean matchesEmailChange(String authorization, String binding) {
        return isValidVerifier(binding) && MessageDigest.isEqual(
                HEX.parseHex(binding), computeMac("apexbank:customer-email-change:v1\0" + authorization));
    }

    public String bindProvisioningStepUp(String authorization) {
        return HEX.formatHex(provisioningDigest(authorization));
    }

    public boolean matchesProvisioningStepUp(String authorization, String binding) {
        return isValidVerifier(binding) && MessageDigest.isEqual(HEX.parseHex(binding), provisioningDigest(authorization));
    }

    private byte[] provisioningDigest(String authorization) {
        return computeMac("apexbank:admin-provisioning-step-up:v1\0" + authorization);
    }

    public String generateSyntheticVerifier() {
        byte[] randomBytes = new byte[VERIFIER_LENGTH_BYTES];

        secureRandom.nextBytes(randomBytes);

        return HEX.formatHex(randomBytes);
    }

    private byte[] computeDigest(
            UUID challengeReference,
            OtpPurpose purpose,
            String code
    ) {
        String message = MESSAGE_PREFIX
                + "\0" + challengeReference
                + "\0" + purpose.name()
                + "\0" + code;
        return computeMac(message);
    }

    private byte[] computeMac(String message) {
        try {
            Mac mac = Mac.getInstance(ALGORITHM);

            mac.init(secretKey);

            return mac.doFinal(
                    message.getBytes(
                            StandardCharsets.UTF_8
                    )
            );

        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException(
                    "OTP cryptographic operation failed"
            );
        }
    }

    private static boolean isValidInput(
            UUID challengeReference,
            OtpPurpose purpose,
            String code
    ) {
        return challengeReference != null
                && purpose != null
                && code != null
                && OtpCodeLength.isSupported(code.length())
                && NUMERIC_CODE.matcher(code).matches();
    }

    private static boolean isValidVerifier(
            String verifier
    ) {
        return verifier != null
                && ENCODED_VERIFIER.matcher(verifier).matches();
    }

    @Override
    public String toString() {
        return "HmacOtpCodeHasher[REDACTED]";
    }
}
