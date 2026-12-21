package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver;
import com.apexbank.modules.auth.application.identity.CustomerPasswordValidator;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.notification.NotificationType;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
class RecoveryPasswordReset {
    private final OtpChallengeRepository challenges;
    private final UserAccountRepository accounts;
    private final AuthenticationEmailResolver emails;
    private final OtpAbuseProtection abuse;
    private final OtpChallengeConsumer consumer;
    private final PasswordEncoder passwords;
    private final AuditRecorder audit;
    private final TransactionTemplate transaction;

    RecoveryPasswordReset(OtpChallengeRepository challenges, UserAccountRepository accounts,
                          AuthenticationEmailResolver emails, OtpAbuseProtection abuse,
                          OtpChallengeConsumer consumer, PasswordEncoder passwords, AuditRecorder audit,
                          PlatformTransactionManager transactions) {
        this.challenges = challenges;
        this.accounts = accounts;
        this.emails = emails;
        this.abuse = abuse;
        this.consumer = consumer;
        this.passwords = passwords;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactions);
    }

    void reset(UUID reference, String newPassword, OtpRequestContext context) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        OtpVerificationContract.requireReference(reference);
        try {
            abuse.admitPasswordReset(reference, context);
            CustomerPasswordValidator.requireValid(newPassword);
            var hint = challenges.findByChallengeReference(reference)
                    .filter(challenge -> challenge.getPurpose() == OtpPurpose.FORGOT_PASSWORD
                            && !challenge.isSynthetic() && challenge.getUserAccount() != null
                            && RecoveryChallengeState.isBound(challenge))
                    .orElseThrow(RecoveryPasswordReset::invalidChallenge);
            UUID ownerId = hint.getUserAccount().getId();
            var identity = OtpRecoveryIdentity.fromContextPayload(hint.getContextPayload())
                    .orElseThrow(RecoveryPasswordReset::invalidChallenge);

            // Only a usable challenge can incur the cost of hashing. The second transaction
            // repeats the authoritative checks because hashing runs with no locks held.
            transaction.executeWithoutResult(status -> complete(reference, ownerId, identity, null));
            String hash = passwords.encode(newPassword);
            transaction.executeWithoutResult(status -> complete(reference, ownerId, identity, hash));
            log.atInfo().addKeyValue("event", "CUSTOMER_PASSWORD_RESET")
                    .addKeyValue("operation", "PASSWORD_RESET").addKeyValue("outcome", "SUCCEEDED")
                    .log("Customer password reset committed");
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw switch (rejected.reason()) {
                case CHALLENGE_EXPIRED -> OtpVerificationContract.rejected(OtpVerificationOutcome.CHALLENGE_EXPIRED);
                case ALREADY_CONSUMED -> new ApexBankException("CHALLENGE_ALREADY_CONSUMED", HttpStatus.CONFLICT,
                        "The OTP challenge has already been consumed.");
                default -> invalidChallenge();
            };
        } catch (DataAccessException | TransactionException unavailable) {
            throw RecoveryOtpIssuer.recoveryUnavailable();
        }
    }

    private void complete(UUID reference, UUID ownerId, OtpRecoveryIdentity identity, String passwordHash) {
        challenges.acquireRecoveryIdentityLock(identity.lockKey());
        var owner = accounts.findByIdForUpdate(ownerId)
                .filter(account -> account.getRole() == UserRole.CUSTOMER)
                .orElseThrow(RecoveryPasswordReset::invalidChallenge);
        String email = emails.resolve(owner).orElseThrow(RecoveryPasswordReset::invalidChallenge);
        var challenge = challenges.findByChallengeReferenceForUpdate(reference)
                .filter(row -> RecoveryChallengeState.isBound(row)
                        && OtpRecoveryIdentity.fromContextPayload(row.getContextPayload())
                                .filter(identity::equals).isPresent())
                .orElseThrow(RecoveryPasswordReset::invalidChallenge);
        var now = consumer.requireVerifiedRecovery(challenge, ownerId, OtpPurpose.FORGOT_PASSWORD);
        if (!RecoveryChallengeState.matches(challenge, owner, email, abuse)) {
            throw invalidChallenge();
        }
        if (passwordHash != null) {
            consumer.consumeVerifiedRecovery(challenge, ownerId, OtpPurpose.FORGOT_PASSWORD);
            owner.replaceCustomerPasswordHash(passwordHash, now);
            accounts.saveAndFlush(owner);
            audit.recordActorOutcome(ownerId, UserRole.CUSTOMER.name(), null, "CUSTOMER_PASSWORD_RESET",
                    "USER_ACCOUNT", ownerId.toString(),
                AuditCommunication.user(NotificationType.PASSWORD_CHANGED, ownerId, ownerId));
        }
    }

    private static ApexBankException invalidChallenge() {
        return OtpVerificationContract.rejected(OtpVerificationOutcome.INVALID_CHALLENGE);
    }
}
