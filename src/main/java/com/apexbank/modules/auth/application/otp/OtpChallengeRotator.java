package com.apexbank.modules.auth.application.otp;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.Delivery;
import com.apexbank.modules.auth.application.otp.OtpChallengeIssuer.IssuanceResult;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;

import java.time.Instant;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.stereotype.Service;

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
class OtpChallengeRotator {

    private static final int MAX_REPLACEMENT_GENERATION_ATTEMPTS = 5;

    private final OtpChallengeRepository repository;
    private final SecureRandomOtpGenerator generator;
    private final HmacOtpCodeHasher hasher;
    private final AuditRecorder auditRecorder;

    OtpChallengeRotator(
            OtpChallengeRepository repository,
            SecureRandomOtpGenerator generator,
            HmacOtpCodeHasher hasher,
            AuditRecorder auditRecorder
    ) {
        this.repository = repository;
        this.generator = generator;
        this.hasher = hasher;
        this.auditRecorder = auditRecorder;
    }

    // Invoked only within the issuer's transaction after authoritative locking.

    IssuanceResult reuseOrRotateRecoveryWithoutDelivery(
            OtpChallenge challenge,
            OtpPolicy policy,
            Instant now,
            UUID rotationReference
    ) {
        if (challenge.getStatus() != OtpChallengeStatus.PENDING
                || challenge.isExpiredAt(now)
                || challenge.getAttemptCount() >= policy.maxAttempts()) {

            throw new IllegalStateException(
                    "Invalid OTP challenge");
        }

        if (!challenge.isSynthetic()) {
            // Keep the public issuance timestamp and length until rotation is allowed.
            challenge.suppressRecovery(now);
        }

        if (now.isBefore(
                challenge.getLastCodeIssuedAt()
                        .plus(policy.resendCooldown()))) {

            return IssuanceResult.reused(challenge, policy, now);
        }

        requireRotationAuthorization(
                challenge, rotationReference);

        rotateSyntheticVerifier(challenge, policy.length(), now);

        repository.saveAndFlush(challenge);

        auditRecorder.recordSystemEvent(
                "OTP_CHALLENGE_RESENT",
                "OTP_CHALLENGE",
                challenge.getId().toString()
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "OTP_CHALLENGE_RESENT")
                            .addKeyValue("operation", "OTP_ISSUANCE")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("OTP state transition committed");
                }
            });
        }

        return IssuanceResult.changed(challenge, null, policy, now);
    }

    IssuanceResult reuseOrRotateRealChallenge(
            OtpChallenge challenge,
            String normalizedEmail,
            OtpPolicy policy,
            Instant now,
            UUID rotationReference
    ) {
        if (challenge.getStatus() != OtpChallengeStatus.PENDING
                || challenge.isRecoverySuppressed()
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
            return IssuanceResult.reused(challenge, policy, now);
        }

        requireRotationAuthorization(
                challenge, rotationReference);

        String replacementCode =
                generateAndRotateCode(challenge, policy, now);

        repository.saveAndFlush(challenge);

        auditRecorder.recordSystemEvent(
                "OTP_CHALLENGE_RESENT",
                "OTP_CHALLENGE",
                challenge.getId().toString()
        );

        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    log.atInfo()
                            .addKeyValue("event", "OTP_CHALLENGE_RESENT")
                            .addKeyValue("operation", "OTP_ISSUANCE")
                            .addKeyValue("outcome", "SUCCEEDED")
                            .log("OTP state transition committed");
                }
            });
        }

        return IssuanceResult.changed(
                challenge,
                new Delivery(
                        challenge.getTargetEmail(),
                        replacementCode
                ), policy, now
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
                challenge.rotateCode(candidateHash, now, candidateCode.length());

                return candidateCode;
            }
        }

        throw new IllegalStateException(
                "Unable to generate a distinct OTP replacement"
        );
    }

    private void rotateSyntheticVerifier(
            OtpChallenge challenge,
            int codeLength,
            Instant now
    ) {
        for (int attempt = 0;
             attempt < MAX_REPLACEMENT_GENERATION_ATTEMPTS;
             attempt++) {

            String candidateHash =
                    hasher.generateSyntheticVerifier();

            if (!challenge.getCodeHash().equals(candidateHash)) {
                challenge.rotateCode(candidateHash, now, codeLength);

                return;
            }
        }

        throw new IllegalStateException(
                "Unable to generate a distinct OTP replacement"
        );
    }

    private static void requireRotationAuthorization(
            OtpChallenge challenge,
            UUID rotationReference
    ) {
        if (!challenge.getChallengeReference()
                .equals(rotationReference)) {

            throw new com.apexbank.shared.exception.ApexBankException(
                    "OTP_ISSUANCE_RETRY_REQUIRED",
                    org.springframework.http.HttpStatus.CONFLICT,
                    "The OTP challenge changed. Please retry the request."
            );
        }
    }
}
