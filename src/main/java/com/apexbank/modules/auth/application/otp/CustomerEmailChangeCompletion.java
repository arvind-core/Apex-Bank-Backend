package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.audit.domain.AuditCommunication;
import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.authenticationUnavailable;
import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.customerActor;
import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.emailAlreadyInUse;
import static com.apexbank.modules.auth.application.otp.EmailChangeAccountAccess.invalidChallenge;
import static com.apexbank.modules.auth.domain.otp.OtpPurpose.CUSTOMER_EMAIL_CHANGE_NEW;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.IdentityUniqueConstraint;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceException;
import com.apexbank.shared.notification.NotificationType;
import java.util.Locale;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

@Slf4j
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
class CustomerEmailChangeCompletion {
    private final EmailChangeAccountAccess access;
    private final CustomerIdentityService customers;
    private final OtpChallengeConsumer consumer;
    private final OtpAbuseProtection abuse;
    private final OtpChallengeIssuer issuer;
    private final EntityManager entities;
    private final AuditRecorder audit;
    private final TransactionTemplate transaction;

    CustomerEmailChangeCompletion(EmailChangeAccountAccess access, CustomerIdentityService customers,
            OtpChallengeConsumer consumer, OtpAbuseProtection abuse, OtpChallengeIssuer issuer,
            EntityManager entities, AuditRecorder audit, PlatformTransactionManager transactions) {
        this.access = access;
        this.customers = customers;
        this.consumer = consumer;
        this.abuse = abuse;
        this.issuer = issuer;
        this.entities = entities;
        this.audit = audit;
        transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    void complete(AuthenticatedIdentity actor, String email, UUID reference, String trustedIp) {
        OtpChallengeIssuer.requireStandaloneTransaction();
        UUID ownerId = customerActor(actor).orElseThrow(EmailChangeAccountAccess::accessDenied);
        OtpVerificationContract.requireReference(reference);
        abuse.admitEmailChangeCompletion(ownerId, reference, OtpRequestContext.fromTrustedIp(trustedIp));
        String target = access.normalize(email);
        try {
            transaction.executeWithoutResult(status -> replaceLocked(ownerId, target, reference));
        } catch (OtpChallengeConsumer.ConsumptionRejectedException rejected) {
            throw switch (rejected.reason()) {
                case ALREADY_CONSUMED -> alreadyConsumed();
                case CHALLENGE_EXPIRED -> OtpVerificationContract.rejected(OtpVerificationOutcome.CHALLENGE_EXPIRED);
                default -> invalidChallenge();
            };
        } catch (DataAccessException | TransactionException | PersistenceException failure) {
            if (IdentityUniqueConstraint.violatedBy(failure).filter(IdentityUniqueConstraint.CUSTOMER_EMAIL::equals)
                    .isPresent()) {
                throw emailAlreadyInUse();
            }
            log.atError().addKeyValue("event", "CUSTOMER_EMAIL_CHANGE_UNAVAILABLE")
                    .addKeyValue("operation", "CUSTOMER_EMAIL_CHANGE").addKeyValue("outcome", "FAILED")
                    .log("Primary email replacement failed");
            throw authenticationUnavailable();
        }

        log.atInfo().addKeyValue("event", "CUSTOMER_PRIMARY_EMAIL_CHANGED")
                .addKeyValue("operation", "CUSTOMER_EMAIL_CHANGE").addKeyValue("outcome", "SUCCEEDED")
                .log("Primary email replacement committed");
    }

    private void replaceLocked(UUID ownerId, String target, UUID reference) {
        var owner = access.lockCustomer(ownerId);
        String lockedEmail = customers.lockPrimaryEmailForUpdate(owner.id(), owner.customerId())
                .orElseThrow(CustomerEmailChangeCompletion::concurrentChange);
        var challenge = access.lockChallenge(owner, reference, CUSTOMER_EMAIL_CHANGE_NEW);
        if (challenge.getStatus() == OtpChallengeStatus.CONSUMED) {
            throw alreadyConsumed();
        }

        var binding = access.readBinding(owner, challenge);
        if (!owner.matches(binding) || !lockedEmail.toLowerCase(Locale.ROOT).equals(binding.originalEmail())) {
            throw concurrentChange();
        }
        if (!target.equals(binding.newEmail())) {
            throw invalidChallenge();
        }
        if (challenge.isExpiredAt(issuer.currentTime())) {
            throw OtpVerificationContract.rejected(OtpVerificationOutcome.CHALLENGE_EXPIRED);
        }
        if (challenge.getStatus() == OtpChallengeStatus.PENDING) {
            throw new ApexBankException("EMAIL_VERIFICATION_REQUIRED", HttpStatus.CONFLICT,
                    "The new email must be verified before replacement.");
        }

        consumer.requireVerifiedNewEmail(challenge, owner.id());
        access.requireAvailable(target);
        customers.replaceLockedPrimaryEmail(owner.id(), owner.customerId(), target);
        // The customer flush advances the managed account's revision through the V11 trigger.
        entities.refresh(owner.account());
        consumer.consumeVerifiedNewEmail(challenge, owner.id());
        audit.recordActorOutcome(owner.id(), UserRole.CUSTOMER.name(), null, "CUSTOMER_PRIMARY_EMAIL_CHANGED",
                "CUSTOMER", owner.customerId().toString(),
                AuditCommunication.user(NotificationType.EMAIL_CHANGED, owner.id(), owner.customerId()));
        entities.flush();
    }

    private static ApexBankException alreadyConsumed() {
        return new ApexBankException("CHALLENGE_ALREADY_CONSUMED", HttpStatus.CONFLICT,
                "The OTP challenge has already been consumed.");
    }

    private static ApexBankException concurrentChange() {
        return new ApexBankException("CONCURRENT_PROFILE_CHANGE", HttpStatus.CONFLICT,
                "The customer identity changed. Start a new primary email change.");
    }
}
