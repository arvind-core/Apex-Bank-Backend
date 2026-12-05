package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.shared.email.EmailSender;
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

    private static final int MAX_REPLACEMENT_GENERATION_ATTEMPTS = 5;

    private final OtpChallengeRepository repository;
    private final UserAccountRepository userAccountRepository;
    private final SecureRandomOtpGenerator generator;
    private final HmacOtpCodeHasher hasher;
    private final Clock clock;
    private final Validator validator;
    private final TransactionTemplate transaction;
    private final AuditRecorder auditRecorder;
    private final EmailSender emailSender;
    private final OtpActiveCache activeCache;

    OtpChallengeIssuer(
            OtpChallengeRepository repository,
            UserAccountRepository userAccountRepository,
            SecureRandomOtpGenerator generator,
            HmacOtpCodeHasher hasher,
            Clock clock,
            Validator validator,
            PlatformTransactionManager transactionManager,
            AuditRecorder auditRecorder,
            EmailSender emailSender,
            OtpActiveCache activeCache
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
        this.emailSender = emailSender;
        this.activeCache = activeCache;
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

    public IssuedChallenge resendLogin(
            UUID ownerId,
            UUID reference,
            OtpPolicy policy
    ) {
        return resendRealChallenge(
                ownerId,
                reference,
                OtpPurpose.LOGIN,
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

    public IssuedChallenge resendRecovery(
            UUID ownerId,
            UUID reference,
            OtpPurpose purpose,
            OtpPolicy policy
    ) {
        requireRecoveryPurpose(purpose);

        return resendRealChallenge(
                ownerId,
                reference,
                purpose,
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

        IssuanceResult result = transaction.execute(status -> {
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

            return IssuanceResult.changed(challenge, null);
        });
        return completeIssuance(result);
    }

    public IssuedChallenge resendSyntheticRecovery(
            UUID reference,
            OtpPurpose purpose,
            OtpPolicy policy
    ) {
        requireStandaloneTransaction();
        requireRecoveryPurpose(purpose);
        requirePolicy(policy);

        if (reference == null) {
            throw new IllegalArgumentException(
                    "OTP challenge reference is required"
            );
        }

        IssuanceResult result = transaction.execute(status -> {
            OtpChallenge challenge = repository
                    .findByChallengeReferenceForUpdate(reference)
                    .orElseThrow(() ->
                            new IllegalStateException(
                                    "Invalid OTP challenge"
                            )
                    );

            Instant now = currentTime();

            if (!challenge.isSynthetic()
                    || challenge.getPurpose() != purpose
                    || challenge.getStatus()
                    != OtpChallengeStatus.PENDING
                    || challenge.isExpiredAt(now)
                    || challenge.getAttemptCount()
                    >= policy.maxAttempts()) {

                throw new IllegalStateException(
                        "Invalid OTP challenge"
                );
            }

            if (now.isBefore(
                    challenge.getLastCodeIssuedAt()
                            .plus(policy.resendCooldown())
            )) {
                return IssuanceResult.reused(challenge);
            }

            rotateSyntheticVerifier(challenge, now);

            repository.saveAndFlush(challenge);

            auditRecorder.recordSystemEvent(
                    "OTP_CHALLENGE_RESENT",
                    "OTP_CHALLENGE",
                    challenge.getId().toString()
            );

            return IssuanceResult.changed(challenge, null);
        });
        return completeIssuance(result);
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

        IssuanceResult result = transaction.execute(status -> {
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

            List<OtpChallenge> activeChallenges =
                    existingChallenges.stream()
                            .filter(challenge ->
                                    !challenge.isExpiredAt(now)
                            )
                            .toList();

            if (activeChallenges.size() > 1) {
                throw new IllegalStateException(
                        "Multiple active OTP challenges exist"
                );
            }

            if (!activeChallenges.isEmpty()) {
                return reuseOrRotateRealChallenge(
                        activeChallenges.getFirst(),
                        normalizedEmail,
                        policy,
                        now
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

            return IssuanceResult.changed(
                    challenge,
                    new Delivery(normalizedEmail, code)
            );
        });
        return completeIssuance(result);
    }

    private IssuedChallenge resendRealChallenge(
            UUID ownerId,
            UUID reference,
            OtpPurpose purpose,
            OtpPolicy policy
    ) {
        requireStandaloneTransaction();
        requirePolicy(policy);

        if (ownerId == null || reference == null) {
            throw new IllegalArgumentException(
                    "OTP owner and challenge reference are required"
            );
        }

        IssuanceResult result = transaction.execute(status -> {

            userAccountRepository.findByIdForUpdate(ownerId)
                    .orElseThrow(() ->
                            new IllegalStateException(
                                    "Invalid OTP challenge"
                            )
                    );

            List<OtpChallenge> existingChallenges =
                    repository.findByOwnerAndPurposeForUpdate(
                            ownerId,
                            purpose,
                            ACTIVE_STATES
                    );

            Instant now = currentTime();

            List<OtpChallenge> activeChallenges =
                    existingChallenges.stream()
                            .filter(challenge ->
                                    !challenge.isExpiredAt(now)
                            )
                            .toList();

            if (activeChallenges.size() > 1) {
                throw new IllegalStateException(
                        "Multiple active OTP challenges exist"
                );
            }

            OtpChallenge challenge = activeChallenges.stream()
                    .filter(existing ->
                            reference.equals(
                                    existing.getChallengeReference()
                            )
                    )
                    .findFirst()
                    .orElseThrow(() ->
                            new IllegalStateException(
                                    "Invalid OTP challenge"
                            )
                    );

            return reuseOrRotateRealChallenge(
                    challenge,
                    challenge.getTargetEmail(),
                    policy,
                    now
            );
        });
        return completeIssuance(result);
    }

    private IssuanceResult reuseOrRotateRealChallenge(
            OtpChallenge challenge,
            String normalizedEmail,
            OtpPolicy policy,
            Instant now
    ) {
        if (challenge.getStatus() != OtpChallengeStatus.PENDING
                || !normalizedEmail.equals(challenge.getTargetEmail())
                || challenge.getAttemptCount() >= policy.maxAttempts()) {

            throw new IllegalStateException(
                    "An active OTP challenge already exists"
            );
        }

        if (now.isBefore(
                challenge.getLastCodeIssuedAt()
                        .plus(policy.resendCooldown())
        )) {
            return IssuanceResult.reused(challenge);
        }

        String replacementCode =
                generateAndRotateCode(challenge, policy, now);

        repository.saveAndFlush(challenge);

        auditRecorder.recordSystemEvent(
                "OTP_CHALLENGE_RESENT",
                "OTP_CHALLENGE",
                challenge.getId().toString()
        );

        return IssuanceResult.changed(
                challenge,
                new Delivery(
                        challenge.getTargetEmail(),
                        replacementCode
                )
        );
    }

    private String generateAndRotateCode(
            OtpChallenge challenge,
            OtpPolicy policy,
            Instant now
    ) {
        for (int attempt = 0;
             attempt < MAX_REPLACEMENT_GENERATION_ATTEMPTS;
             attempt++) {

            String candidateCode =
                    generator.generate(policy.length());

            String candidateHash = hasher.hash(
                    challenge.getChallengeReference(),
                    challenge.getPurpose(),
                    candidateCode
            );

            if (!challenge.getCodeHash().equals(candidateHash)) {
                challenge.rotateCode(candidateHash, now);

                return candidateCode;
            }
        }

        throw new IllegalStateException(
                "Unable to generate a distinct OTP replacement"
        );
    }

    private void rotateSyntheticVerifier(
            OtpChallenge challenge,
            Instant now
    ) {
        for (int attempt = 0;
             attempt < MAX_REPLACEMENT_GENERATION_ATTEMPTS;
             attempt++) {

            String candidateHash =
                    hasher.generateSyntheticVerifier();

            if (!challenge.getCodeHash().equals(candidateHash)) {
                challenge.rotateCode(candidateHash, now);

                return;
            }
        }

        throw new IllegalStateException(
                "Unable to generate a distinct OTP replacement"
        );
    }

    private IssuedChallenge completeIssuance(
            IssuanceResult result
    ) {
        requireStandaloneTransaction();

        if (result.snapshot() != null) {
            activeCache.publish(result.snapshot());
        }

        return submitDelivery(result.issued());
    }

    private IssuedChallenge submitDelivery(
            IssuedChallenge issued
    ) {
        Delivery delivery = issued.delivery();

        if (delivery == null) {
            return issued;
        }

        requireStandaloneTransaction();

        emailSender.send(
                delivery.targetEmail(),
                "Apex Bank verification code",
                "Your Apex Bank verification code is: "
                        + delivery.code()
                        + "\n\nDo not share this code with anyone."
        );

        return issued;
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

    private record IssuanceResult(
            IssuedChallenge issued,
            OtpActiveCache.Snapshot snapshot
    ) {
        static IssuanceResult changed(
                OtpChallenge challenge,
                Delivery delivery
        ) {
            return new IssuanceResult(
                    new IssuedChallenge(
                            challenge.getChallengeReference(),
                            challenge.getExpiresAt(),
                            delivery
                    ),
                    OtpActiveCache.Snapshot.from(challenge)
            );
        }

        static IssuanceResult reused(
                OtpChallenge challenge
        ) {
            return new IssuanceResult(
                    new IssuedChallenge(
                            challenge.getChallengeReference(),
                            challenge.getExpiresAt(),
                            null
                    ),
                    null
            );
        }

        @Override
        public String toString() {
            return "IssuanceResult[REDACTED]";
        }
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
