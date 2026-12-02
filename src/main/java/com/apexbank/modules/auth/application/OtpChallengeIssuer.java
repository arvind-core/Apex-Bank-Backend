package com.apexbank.modules.auth.application;

import com.apexbank.modules.auth.domain.OtpChallenge;
import com.apexbank.modules.auth.domain.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.OtpPolicy;
import com.apexbank.modules.auth.domain.OtpPurpose;
import com.apexbank.modules.auth.domain.UserAccount;
import com.apexbank.modules.auth.infrastructure.persistence.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.SecureRandomOtpGenerator;
import jakarta.validation.Validator;
import jakarta.validation.constraints.Email;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.apexbank.modules.audit.application.AuditRecorder;

@Service
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
class OtpChallengeIssuer {

    private static final List<OtpChallengeStatus> ACTIVE_STATES =
            List.of(
                    OtpChallengeStatus.PENDING,
                    OtpChallengeStatus.VERIFIED
            );

    private final OtpChallengeRepository repository;
    private final UserAccountRepository userAccountRepository;
    private final SecureRandomOtpGenerator generator;
    private final HmacOtpCodeHasher hasher;
    private final Clock clock;
    private final Validator validator;
    private final TransactionTemplate transaction;
    private final AuditRecorder auditRecorder;

    OtpChallengeIssuer(
            OtpChallengeRepository repository,
            UserAccountRepository userAccountRepository,
            SecureRandomOtpGenerator generator,
            HmacOtpCodeHasher hasher,
            Clock clock,
            Validator validator,
            PlatformTransactionManager transactionManager,
            AuditRecorder auditRecorder
    ) {
        this.repository = repository;
        this.userAccountRepository = userAccountRepository;
        this.generator = generator;
        this.hasher = hasher;
        this.clock = clock;
        this.validator = validator;
        this.auditRecorder = auditRecorder;

        this.transaction =
                new TransactionTemplate(transactionManager);

        this.transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRED
        );

        this.transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
    }

    // Purpose-specific issuance operations

    public IssuedChallenge issueLogin(
            UUID ownerId,
            String targetEmail,
            OtpPolicy policy
    ) {
        return issueRealChallenge(
                ownerId,
                OtpPurpose.LOGIN,
                targetEmail,
                policy
        );
    }

    public IssuedChallenge issueRecovery(
            UUID ownerId,
            OtpPurpose purpose,
            String targetEmail,
            OtpPolicy policy
    ) {
        requireRecoveryPurpose(purpose);

        return issueRealChallenge(
                ownerId,
                purpose,
                targetEmail,
                policy
        );
    }

    public IssuedChallenge issueSyntheticRecovery(
            OtpPurpose purpose,
            OtpPolicy policy
    ) {
        requireStandaloneTransaction();
        requireRecoveryPurpose(purpose);
        requirePolicy(policy);

        return transaction.execute(status -> {
            Instant now = currentTime();
            Instant expiresAt = expiry(now, policy);

            UUID reference = UUID.randomUUID();

            OtpChallenge challenge = OtpChallenge.create(
                    reference,
                    null,
                    purpose,
                    null,
                    null,
                    hasher.generateSyntheticVerifier(),
                    null,
                    null,
                    expiresAt,
                    now
            );

            repository.saveAndFlush(challenge);

            auditRecorder.recordSystemEvent(
                    "OTP_CHALLENGE_ISSUED",
                    "OTP_CHALLENGE",
                    challenge.getId().toString()
            );

            return new IssuedChallenge(
                    reference,
                    expiresAt,
                    null
            );
        });
    }

    // Real challenge issuance

    private IssuedChallenge issueRealChallenge(
            UUID ownerId,
            OtpPurpose purpose,
            String targetEmail,
            OtpPolicy policy
    ) {
        requireStandaloneTransaction();
        requirePolicy(policy);

        if (ownerId == null) {
            throw new IllegalArgumentException(
                    "OTP owner is required"
            );
        }

        String normalizedEmail =
                normalizeEmail(targetEmail);

        return transaction.execute(status -> {
            UserAccount owner = userAccountRepository
                    .findByIdForUpdate(ownerId)
                    .orElseThrow(() ->
                            new IllegalArgumentException(
                                    "OTP owner does not exist"
                            )
                    );

            List<OtpChallenge> existingChallenges =
                    repository.findByOwnerAndPurposeForUpdate(
                            ownerId,
                            purpose,
                            ACTIVE_STATES
                    );

            Instant now = currentTime();

            boolean activeChallengeExists =
                    existingChallenges.stream()
                            .anyMatch(challenge ->
                                    !challenge.isExpiredAt(now)
                            );

            if (activeChallengeExists) {
                throw new IllegalStateException(
                        "An active OTP challenge already exists"
                );
            }

            Instant expiresAt = expiry(now, policy);

            UUID reference = UUID.randomUUID();

            String code = generator.generate(policy.length());

            String verifier = hasher.hash(
                    reference,
                    purpose,
                    code
            );

            OtpChallenge challenge = OtpChallenge.create(
                    reference,
                    owner,
                    purpose,
                    normalizedEmail,
                    null,
                    verifier,
                    null,
                    null,
                    expiresAt,
                    now
            );

            repository.saveAndFlush(challenge);

            auditRecorder.recordSystemEvent(
                    "OTP_CHALLENGE_ISSUED",
                    "OTP_CHALLENGE",
                    challenge.getId().toString()
            );

            return new IssuedChallenge(
                    reference,
                    expiresAt,
                    new Delivery(normalizedEmail, code)
            );
        });
    }

    // Transaction validation

    private static void requireStandaloneTransaction() {
        if (TransactionSynchronizationManager
                .isActualTransactionActive()
                || TransactionSynchronizationManager
                .isSynchronizationActive()) {
            throw new IllegalTransactionStateException(
                    "OTP issuance requires a standalone transaction"
            );
        }
    }

    // Policy and input validation

    private static void requirePolicy(OtpPolicy policy) {
        if (policy == null) {
            throw new IllegalArgumentException(
                    "Effective OTP policy is required"
            );
        }
    }

    private static void requireRecoveryPurpose(
            OtpPurpose purpose
    ) {
        if (purpose != OtpPurpose.FORGOT_USER_ID
                && purpose != OtpPurpose.FORGOT_PASSWORD) {
            throw new IllegalArgumentException(
                    "Unsupported OTP recovery purpose"
            );
        }
    }

    private String normalizeEmail(String email) {
        if (email == null
                || email.chars().anyMatch(Character::isISOControl)) {
            throw invalidDestination();
        }

        String normalized = email.trim()
                .toLowerCase(Locale.ROOT);

        if (normalized.isBlank()
                || normalized.length() > 254
                || !validator.validate(
                new EmailAddress(normalized)
        ).isEmpty()) {
            throw invalidDestination();
        }

        return normalized;
    }

    private static IllegalArgumentException invalidDestination() {
        return new IllegalArgumentException(
                "Invalid OTP delivery destination"
        );
    }

    // PostgreSQL-compatible timestamps

    private Instant currentTime() {
        return clock.instant()
                .truncatedTo(ChronoUnit.MICROS);
    }

    private static Instant expiry(
            Instant now,
            OtpPolicy policy
    ) {
        return now.plus(policy.validityDuration())
                .truncatedTo(ChronoUnit.MICROS);
    }

    private record EmailAddress(@Email String value) {
    }

    // Internal issuance result

    record IssuedChallenge(
            UUID challengeReference,
            Instant expiresAt,
            Delivery delivery
    ) {
        @Override
        public String toString() {
            return "IssuedChallenge[REDACTED]";
        }
    }

    record Delivery(
            String targetEmail,
            String code
    ) {
        @Override
        public String toString() {
            return "Delivery[REDACTED]";
        }
    }
}