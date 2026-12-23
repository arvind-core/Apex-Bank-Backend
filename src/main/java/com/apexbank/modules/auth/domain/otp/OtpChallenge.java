package com.apexbank.modules.auth.domain.otp;

import com.apexbank.modules.auth.domain.identity.UserAccount;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.annotations.UuidGenerator;
import org.hibernate.type.SqlTypes;


@Entity
@Table(name = "otp_challenge")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class OtpChallenge {

    @Id
    @GeneratedValue
    @UuidGenerator(style = UuidGenerator.Style.TIME)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(
            name = "challenge_reference",
            nullable = false,
            unique = true,
            updatable = false
    )
    private UUID challengeReference;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_account_id", updatable = false)
    private UserAccount userAccount;

    @Enumerated(EnumType.STRING)
    @Column(
            name = "purpose",
            nullable = false,
            length = 64,
            updatable = false
    )
    private OtpPurpose purpose;

    @Column(name = "target_email", length = 254, updatable = false)
    private String targetEmail;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "context_payload", columnDefinition = "jsonb")
    private Map<String, Object> contextPayload;

    @Column(
            name = "code_hash",
            nullable = false,
            columnDefinition = "text"
    )
    private String codeHash;

    @Column(name = "code_length")
    private Integer codeLength;

    @Column(name = "recovery_suppressed", nullable = false)
    private boolean recoverySuppressed;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private OtpChallengeStatus status;

    @Column(name = "verified_at")
    private Instant verifiedAt;

    @Column(name = "consumed_at")
    private Instant consumedAt;

    @Column(name = "expires_at", nullable = false)
    private Instant expiresAt;

    @Column(name = "attempt_count", nullable = false)
    private int attemptCount;

    @Column(
            name = "request_fingerprint",
            columnDefinition = "text",
            updatable = false
    )
    private String requestFingerprint;

    @Column(name = "idempotency_key", columnDefinition = "text")
    private String idempotencyKey;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Column(name = "last_code_issued_at", nullable = false)
    private Instant lastCodeIssuedAt;

    public static OtpChallenge create(
            UUID challengeReference,
            UserAccount userAccount,
            OtpPurpose purpose,
            String targetEmail,
            Map<String, Object> contextPayload,
            String codeHash,
            String requestFingerprint,
            String idempotencyKey,
            Instant expiresAt,
            Instant now
    ) {
        return create(challengeReference, userAccount, purpose, targetEmail, contextPayload, codeHash,
                requestFingerprint, idempotencyKey, expiresAt, now, null);
    }

    public static OtpChallenge create(
            UUID challengeReference,
            UserAccount userAccount,
            OtpPurpose purpose,
            String targetEmail,
            Map<String, Object> contextPayload,
            String codeHash,
            String requestFingerprint,
            String idempotencyKey,
            Instant expiresAt,
            Instant now,
            Integer codeLength
    ) {
        if (challengeReference == null) {
            throw new IllegalArgumentException(
                    "OTP challenge reference is required"
            );
        }

        if (purpose == null) {
            throw new IllegalArgumentException(
                    "OTP purpose is required"
            );
        }

        validateUserContext(userAccount, purpose);

        boolean synthetic = userAccount == null
                && isRecoveryPurpose(purpose);

        String normalizedEmail = normalizeTargetEmail(
                targetEmail,
                synthetic
        );

        requireNonBlank(codeHash, "OTP code hash");

        validateOptionalNonBlank(
                requestFingerprint,
                "Request fingerprint"
        );

        validateOptionalNonBlank(
                idempotencyKey,
                "Idempotency key"
        );

        requireTimestamp(now);
        requireTimestamp(expiresAt);

        if (!expiresAt.isAfter(now)) {
            throw new IllegalArgumentException(
                    "OTP expiry must be after creation"
            );
        }

        if (purpose == OtpPurpose.REGISTER_CUSTOMER
                && contextPayload == null) {
            throw new IllegalArgumentException(
                    "Registration context is required"
            );
        }

        OtpChallenge challenge = new OtpChallenge();

        challenge.challengeReference = challengeReference;
        challenge.userAccount = userAccount;
        challenge.purpose = purpose;
        challenge.targetEmail = normalizedEmail;
        challenge.contextPayload = copyContext(contextPayload);
        challenge.codeHash = codeHash;
        challenge.codeLength = validatedLength(codeLength);
        challenge.status = OtpChallengeStatus.PENDING;
        challenge.expiresAt = expiresAt;
        challenge.attemptCount = 0;
        challenge.requestFingerprint = requestFingerprint;
        challenge.idempotencyKey = idempotencyKey;
        challenge.createdAt = now;
        challenge.updatedAt = now;
        challenge.lastCodeIssuedAt = now;

        return challenge;
    }

    public Map<String, Object> getContextPayload() {
        return copyContext(contextPayload);
    }

    public boolean isSynthetic() {
        return userAccount == null
                && isRecoveryPurpose(purpose);
    }

    public boolean isExpiredAt(Instant now) {
        requireTimestamp(now);

        return !now.isBefore(expiresAt);
    }

    public void recordFailedAttempt(Instant now) {
        requireStatus(OtpChallengeStatus.PENDING);
        validateTransitionTime(now);
        requireNotExpired(now);

        if (attemptCount == Integer.MAX_VALUE) {
            throw new IllegalStateException(
                    "OTP attempt counter cannot be incremented"
            );
        }

        attemptCount++;
        updatedAt = now;
    }

    public void rotateCode(
            String replacementCodeHash,
            Instant now
    ) {
        rotateCode(replacementCodeHash, now, null);
    }

    public void rotateCode(String replacementCodeHash, Instant now, Integer replacementLength) {
        requireStatus(OtpChallengeStatus.PENDING);
        validateTransitionTime(now);
        requireNotExpired(now);

        requireNonBlank(replacementCodeHash, "OTP replacement code hash");

        if (codeHash.equals(replacementCodeHash)) {
            throw new IllegalArgumentException(
                    "OTP replacement code hash must differ from the current hash"
            );
        }

        codeLength = validatedLength(replacementLength);
        codeHash = replacementCodeHash;
        lastCodeIssuedAt = now;
        updatedAt = now;
    }

    public void suppressRecovery(Instant now) {
        requireStatus(OtpChallengeStatus.PENDING);
        validateTransitionTime(now);
        requireNotExpired(now);
        if (userAccount == null || !isRecoveryPurpose(purpose)) {
            throw new IllegalStateException("Suppression requires an owned recovery challenge");
        }
        if (!recoverySuppressed) {
            recoverySuppressed = true;
            updatedAt = now;
        }
    }

    public void markVerified(
            Instant now,
            Instant consumptionDeadline
    ) {
        requireStatus(OtpChallengeStatus.PENDING);
        validateTransitionTime(now);
        requireNotExpired(now);

        if (isSynthetic()) {
            throw new IllegalStateException(
                    "Synthetic OTP challenge cannot be verified"
            );
        }

        if (recoverySuppressed) {
            throw new IllegalStateException("Suppressed recovery challenge cannot be verified");
        }

        requireTimestamp(consumptionDeadline);

        if (!consumptionDeadline.isAfter(now)) {
            throw new IllegalArgumentException(
                    "Consumption deadline must be after verification"
            );
        }

        status = OtpChallengeStatus.VERIFIED;
        verifiedAt = now;
        expiresAt = consumptionDeadline;
        updatedAt = now;
    }

    public void bindRegistrationCompletion(
            String expectedFingerprint,
            String completionKeyDigest,
            Instant now
    ) {
        if (purpose != OtpPurpose.REGISTER_CUSTOMER
                || userAccount != null) {

            throw new IllegalStateException(
                    "Registration completion binding requires "
                            + "an unowned registration challenge"
            );
        }

        requireStatus(OtpChallengeStatus.VERIFIED);
        validateTransitionTime(now);
        requireNotExpired(now);

        if (contextPayload == null) {

            throw new IllegalStateException(
                    "Registration context is unavailable"
            );
        }

        if (expectedFingerprint == null
                || !expectedFingerprint.matches("[0-9a-f]{64}")
                || !expectedFingerprint.equals(requestFingerprint)) {

            throw new IllegalArgumentException(
                    "Invalid registration fingerprint binding"
            );
        }

        if (completionKeyDigest == null
                || !completionKeyDigest.matches("[0-9a-f]{64}")) {

            throw new IllegalArgumentException(
                    "Invalid registration completion key digest"
            );
        }

        if (idempotencyKey != null) {

            if (!idempotencyKey.equals(completionKeyDigest)) {

                throw new IllegalStateException(
                        "Registration completion binding "
                                + "cannot be replaced"
                );
            }

            return;
        }

        idempotencyKey = completionKeyDigest;
        updatedAt = now;
    }

    public void markConsumed(Instant now) {
        requireStatus(OtpChallengeStatus.VERIFIED);
        validateTransitionTime(now);
        requireNotExpired(now);

        if (isSynthetic()) {
            throw new IllegalStateException(
                    "Synthetic OTP challenge cannot be consumed"
            );
        }

        status = OtpChallengeStatus.CONSUMED;
        consumedAt = now;
        updatedAt = now;

        if (purpose == OtpPurpose.REGISTER_CUSTOMER || purpose == OtpPurpose.CHANGE_PASSWORD
                || purpose == OtpPurpose.EMPLOYEE_CHANGE_PASSWORD
                || purpose == OtpPurpose.CUSTOMER_EMAIL_CHANGE_CURRENT
                || purpose == OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW || purpose.isProvisioningStepUp()
                || purpose.isCustomerBoundAction() || purpose.isTelegramLinkage()) {
            contextPayload = null;
        }
    }

    // User and purpose validation

    private static boolean isRecoveryPurpose(OtpPurpose purpose) {
        return purpose == OtpPurpose.FORGOT_USER_ID
                || purpose == OtpPurpose.FORGOT_PASSWORD || purpose.isEmployeeRecovery();
    }

    private static void validateUserContext(
            UserAccount userAccount,
            OtpPurpose purpose
    ) {
        if (purpose == OtpPurpose.REGISTER_CUSTOMER) {
            if (userAccount != null) {
                throw new IllegalArgumentException(
                        "Registration challenge cannot have a user account"
                );
            }

            return;
        }

        if (userAccount == null && !isRecoveryPurpose(purpose)) {
            throw new IllegalArgumentException(
                    "User account is required for this OTP purpose"
            );
        }
        if (userAccount != null && purpose.isEmployeeRecovery() && !userAccount.getRole().isEmployee()) {
            throw new IllegalArgumentException("Employee recovery requires an employee account");
        }
    }

    // Field validation

    private static String normalizeTargetEmail(
            String targetEmail,
            boolean synthetic
    ) {
        if (targetEmail == null && synthetic) {
            return null;
        }

        requireNonBlank(targetEmail, "Target email");

        String normalizedEmail = targetEmail
                .trim()
                .toLowerCase(Locale.ROOT);

        if (normalizedEmail.length() > 254) {
            throw new IllegalArgumentException(
                    "Target email exceeds maximum length"
            );
        }

        return normalizedEmail;
    }

    private static void requireNonBlank(
            String value,
            String fieldName
    ) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(
                    fieldName + " is required and must not be blank"
            );
        }
    }

    private static void validateOptionalNonBlank(
            String value,
            String fieldName
    ) {
        if (value != null) {
            requireNonBlank(value, fieldName);
        }
    }

    private static Integer validatedLength(Integer codeLength) {
        if (codeLength != null && (codeLength < OtpPolicy.MIN_LENGTH || codeLength > OtpPolicy.MAX_LENGTH)) {
            throw new IllegalArgumentException("Invalid issued OTP code length");
        }
        return codeLength;
    }

    private static void requireTimestamp(Instant timestamp) {
        if (timestamp == null) {
            throw new IllegalArgumentException(
                    "OTP timestamp is required"
            );
        }
    }

    // Lifecycle validation

    private void requireStatus(OtpChallengeStatus expectedStatus) {
        if (status != expectedStatus) {
            throw new IllegalStateException(
                    "Invalid OTP challenge state for this operation"
            );
        }
    }

    private void validateTransitionTime(Instant now) {
        requireTimestamp(now);

        if (now.isBefore(updatedAt)) {
            throw new IllegalArgumentException(
                    "OTP transition timestamp cannot move backwards"
            );
        }
    }

    private void requireNotExpired(Instant now) {
        if (isExpiredAt(now)) {
            throw new IllegalStateException(
                    "OTP challenge has expired"
            );
        }
    }

    // Defensive JSON context copying

    private static Map<String, Object> copyContext(
            Map<String, Object> context
    ) {
        return context == null ? null : copyJsonObject(context);
    }

    private static Map<String, Object> copyJsonObject(
            Map<?, ?> source
    ) {
        Map<String, Object> copy = new LinkedHashMap<>();

        for (Map.Entry<?, ?> entry : source.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                throw new IllegalArgumentException(
                        "OTP context keys must be strings"
                );
            }

            copy.put(key, copyJsonValue(entry.getValue()));
        }

        return Collections.unmodifiableMap(copy);
    }

    private static List<Object> copyJsonArray(List<?> source) {
        List<Object> copy = new ArrayList<>(source.size());

        for (Object value : source) {
            copy.add(copyJsonValue(value));
        }

        return Collections.unmodifiableList(copy);
    }

    private static Object copyJsonValue(Object value) {
        if (value instanceof Map<?, ?> map) {
            return copyJsonObject(map);
        }

        if (value instanceof List<?> list) {
            return copyJsonArray(list);
        }

        if (value == null
                || value instanceof String
                || value instanceof Boolean
                || value instanceof Byte
                || value instanceof Short
                || value instanceof Integer
                || value instanceof Long
                || value instanceof BigInteger
                || value instanceof BigDecimal) {
            return value;
        }

        if (value instanceof Double number
                && Double.isFinite(number)) {
            return number;
        }

        if (value instanceof Float number
                && Float.isFinite(number)) {
            return number;
        }

        throw new IllegalArgumentException(
                "Unsupported OTP context value type"
        );
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }

        if (!(o instanceof OtpChallenge other)) {
            return false;
        }

        UUID currentId = getId();

        return currentId != null
                && currentId.equals(other.getId());
    }

    @Override
    public int hashCode() {
        return OtpChallenge.class.hashCode();
    }
}
