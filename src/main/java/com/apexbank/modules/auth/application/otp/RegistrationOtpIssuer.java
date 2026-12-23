package com.apexbank.modules.auth.application.otp;

import org.springframework.transaction.support.TransactionSynchronization;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.Delivery;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuanceResult;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuedChallenge;
import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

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
@Slf4j
class RegistrationOtpIssuer {

    private final OtpChallengeRepository repository;
    private final SecureRandomOtpGenerator generator;
    private final HmacOtpCodeHasher hasher;
    private final Clock clock;
    private final AuditRecorder auditRecorder;
    private final OtpIssuanceDelivery issuanceDelivery;
    private final OtpChallengeRotator rotator;
    private final OtpPolicyResolver policyResolver;
    private final OtpAbuseProtection abuseProtection;
    private final CustomerIdentityService customerIdentityService;
    private final EntityManager entityManager;
    private final TransactionTemplate transaction;

    RegistrationOtpIssuer(
            OtpChallengeRepository repository,
            SecureRandomOtpGenerator generator,
            HmacOtpCodeHasher hasher,
            Clock clock,
            AuditRecorder auditRecorder,
            OtpIssuanceDelivery issuanceDelivery,
            OtpChallengeRotator rotator,
            OtpPolicyResolver policyResolver,
            OtpAbuseProtection abuseProtection,
            CustomerIdentityService customerIdentityService,
            EntityManager entityManager,
            PlatformTransactionManager transactionManager
    ) {
        this.repository = repository;
        this.generator = generator;
        this.hasher = hasher;
        this.clock = clock;
        this.auditRecorder = auditRecorder;
        this.issuanceDelivery = issuanceDelivery;
        this.rotator = rotator;
        this.policyResolver = policyResolver;
        this.abuseProtection = abuseProtection;
        this.customerIdentityService = customerIdentityService;
        this.entityManager = entityManager;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRED
        );
        this.transaction.setIsolationLevel(
                TransactionDefinition.ISOLATION_READ_COMMITTED
        );
    }

    IssuedChallenge issueRegistration(
            RegistrationContext registration,
            OtpPolicy policy
    ) {
        requireStandaloneTransaction();

        if (registration == null || policy == null) {
            throw new IllegalArgumentException(
                    "Registration context and OTP policy are required"
            );
        }

        IssuanceResult result = transaction.execute(status ->
                createRegistrationChallenge(
                        registration,
                        policy,
                        currentTime()
                )
        );

        return completeIssuance(result);
    }

    IssuedChallenge resendRegistration(UUID reference, OtpRequestContext context) {
        requireStandaloneTransaction();
        abuseProtection.admitResend(false, context);
        return resendAdmittedRegistration(reference, context);
    }

    IssuedChallenge resendAdmittedRegistration(
            UUID reference,
            OtpRequestContext context
    ) {
        requireStandaloneTransaction();

        OtpPolicy policy = policyResolver.resolve();

        if (reference == null) {

            abuseProtection.throttleInvalidResend(
                    null,
                    context
            );

            throw invalidRegistrationChallenge();
        }

        // Preliminary inspection is used only to determine
        // the registration identities to charge.
        OtpChallenge preliminary = repository
                .findByChallengeReference(reference)
                .orElse(null);

        RegistrationContext registration;

        try {

            registration = requireRegistrationContext(
                    preliminary
            );

        } catch (IllegalArgumentException exception) {

            abuseProtection.throttleInvalidResend(
                    reference,
                    context
            );

            throw invalidRegistrationChallenge();
        }

        String admittedFingerprint =
                registration.fingerprint(reference);

        abuseProtection.resendRegistration(
                registration,
                reference,
                context
        );

        IssuanceResult result = transaction.execute(status -> {

            OtpChallenge challenge = repository
                    .findByChallengeReferenceForUpdate(reference)
                    .orElseThrow(
                            RegistrationOtpIssuer::invalidRegistrationChallenge
                    );

            // Reload the authoritative persistent state even
            // if the persistence context already contains
            // an older representation of this challenge.
            entityManager.refresh(
                    challenge,
                    LockModeType.PESSIMISTIC_WRITE
            );

            RegistrationContext lockedRegistration;

            try {

                lockedRegistration =
                        requireRegistrationContext(challenge);

            } catch (IllegalArgumentException exception) {

                throw invalidRegistrationChallenge();
            }

            // The snapshot authorized by the rate limiter
            // must match the authoritative locked snapshot.
            if (!admittedFingerprint.equals(
                    lockedRegistration.fingerprint(reference)
            )) {

                throw invalidRegistrationChallenge();
            }

            if (challenge.getStatus()
                    != OtpChallengeStatus.PENDING) {

                throw invalidRegistrationChallenge();
            }

            // Evaluate time only after acquiring the lock.
            Instant now = currentTime();

            if (challenge.isExpiredAt(now)) {

                throw new ApexBankException(
                        "CHALLENGE_EXPIRED",
                        HttpStatus.CONFLICT,
                        "The OTP challenge has expired."
                );
            }

            if (challenge.getAttemptCount()
                    >= policy.maxAttempts()) {

                throw new ApexBankException(
                        "OTP_ATTEMPTS_EXCEEDED",
                        HttpStatus.CONFLICT,
                        "The permitted OTP attempts have been exceeded."
                );
            }

            return rotator.reuseOrRotateRealChallenge(
                    challenge,
                    lockedRegistration.profile().email(),
                    policy,
                    now,
                    reference
            );
        });

        return completeIssuance(result);
    }

    private IssuanceResult createRegistrationChallenge(
            RegistrationContext registration,
            OtpPolicy policy,
            Instant now
    ) {
        UUID reference = UUID.randomUUID();

        OtpPurpose purpose = OtpPurpose.REGISTER_CUSTOMER;

        String email = registration.profile().email();

        String code = generator.generate(policy.length());

        String fingerprint =
                registration.fingerprint(reference);

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                null,
                purpose,
                email,
                registration.toPayload(),
                hasher.hash(reference, purpose, code),
                fingerprint,
                null,
                expiry(now, policy),
                now,
                code.length()
        );

        repository.saveAndFlush(challenge);

        auditRecorder.recordSystemEvent(
                "OTP_CHALLENGE_ISSUED",
                "OTP_CHALLENGE",
                challenge.getId().toString()
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "OTP_CHALLENGE_ISSUED")
                            .addKeyValue("operation", "OTP_ISSUANCE")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("OTP state transition committed");
                }
            });
        }

        return IssuanceResult.changed(
                challenge,
                new Delivery(email, code), policy, now
        );
    }

    private RegistrationContext requireRegistrationContext(
            OtpChallenge challenge
    ) {

        if (challenge == null
                || challenge.getIdempotencyKey() != null) {

            throw new IllegalArgumentException(
                    "Invalid registration context"
            );
        }

        return RegistrationContext.requireBoundContext(
                challenge,
                customerIdentityService
        );
    }

    private static ApexBankException invalidRegistrationChallenge() {

        return new ApexBankException(
                "INVALID_CHALLENGE",
                HttpStatus.BAD_REQUEST,
                "The OTP challenge is invalid."
        );
    }

    private IssuedChallenge completeIssuance(
            IssuanceResult result
    ) {

        return issuanceDelivery.complete(
                result.issued(),
                result.snapshot()
        );
    }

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

}
