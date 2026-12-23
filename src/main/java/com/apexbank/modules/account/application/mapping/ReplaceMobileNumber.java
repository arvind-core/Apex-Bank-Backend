package com.apexbank.modules.account.application.mapping;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentLifecycle;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentRepository;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentRepository.SourceInstruction;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.identity.IdentityUniqueConstraint;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.upi.application.DefaultPhoneUpi;
import com.apexbank.modules.upi.application.DefaultPhoneUpi.ReplacementMapping;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
public class ReplaceMobileNumber {
    private static final String OPERATION = "REPLACE_CUSTOMER_MOBILE_NUMBER";
    private static final String CONFIRMATION = "SCHEDULED_PAYMENT_DELETION_CONFIRMATION_REQUIRED";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final CustomerProfileIdentity identities;
    private final CustomerIdentityService customers;
    private final AccountRepository accounts;
    private final DefaultPhoneUpi upis;
    private final ScheduledPaymentRepository payments;
    private final ScheduledPaymentLifecycle schedules;
    private final CustomerAccountOtp otp;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final JsonMapper json;
    private final TransactionTemplate transactions;

    ReplaceMobileNumber(CustomerProfileIdentity identities, CustomerIdentityService customers, AccountRepository accounts,
                        DefaultPhoneUpi upis, ScheduledPaymentRepository payments, ScheduledPaymentLifecycle schedules,
                        CustomerAccountOtp otp, IdempotencyService idempotency, AuditRecorder audit, JsonMapper json,
                        PlatformTransactionManager manager) {
        this.identities = identities;
        this.customers = customers;
        this.accounts = accounts;
        this.upis = upis;
        this.payments = payments;
        this.schedules = schedules;
        this.otp = otp;
        this.idempotency = idempotency;
        this.audit = audit;
        this.json = json;
        this.transactions = new TransactionTemplate(manager);
    }

    public Verification start(AuthenticatedIdentity actor, Proposal proposal, String key, String ip) {
        var affected = new AtomicInteger();
        var challenge = otp.startPhoneReplacement(actor, proposal.fingerprint(), key, ip, () -> {
            var prepared = prepare(lockOwner(actor), proposal);
            var ids = prepared.instructions().stream().map(SourceInstruction::getId).toList();
            affected.set(ids.size());
            requireConsent(ids.size(), proposal.confirmScheduledPaymentDeletion());
            return generation(prepared, proposal, key, ids);
        });
        return new Verification(challenge.status(), challenge.challengeId(), challenge.expiresAt(), affected.get(), challenge.timing());
    }

    public CustomerAccountOtp.Challenge verify(AuthenticatedIdentity actor, Proposal proposal, String key, UUID reference,
                                               String code, String ip) {
        return otp.verifyPhoneReplacement(actor, reference, code, ip, () -> {
            var prepared = prepare(lockOwner(actor), proposal);
            var ids = prepared.instructions().stream().map(SourceInstruction::getId).toList();
            requireConsent(ids.size(), proposal.confirmScheduledPaymentDeletion());
            return generation(prepared, proposal, key, ids);
        });
    }

    public Result complete(AuthenticatedIdentity actor, Proposal proposal, String key, UUID reference, String ip) {
        otp.admitPhoneReplacement(actor, reference, ip);
        var fingerprint = RequestFingerprint.builder(OPERATION).text("proposal", proposal.fingerprint().digest())
                .uuid("verificationChallengeId", reference).build();
        try {
            return transactions.execute(tx -> {
                var owner = lockOwner(actor);
                var receipt = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), OPERATION), key,
                        fingerprint, RETENTION, () -> {
                            var result = replace(actor, prepare(owner, proposal), proposal, key, reference);
                            return new Snapshot(result.defaultUpiId(), json.writeValueAsString(result));
                        });
                return json.readValue(receipt.payload(), Result.class);
            });
        } catch (RuntimeException failure) {
            if (IdentityUniqueConstraint.violatedBy(failure).filter(IdentityUniqueConstraint.CUSTOMER_PHONE::equals).isPresent()) {
                throw alreadyInUse();
            }
            throw failure;
        }
    }

    private Result replace(AuthenticatedIdentity actor, Prepared prepared, Proposal proposal, String key, UUID reference) {
        int removed;
        try {
            removed = schedules.removeForSourceUpiDeletion(actor, prepared.customer(), prepared.defaultUpi().upiId(),
                    prepared.branch(), proposal.confirmScheduledPaymentDeletion(),
                    ids -> otp.consumePhoneReplacement(actor, proposal.fingerprint(), key,
                            generation(prepared, proposal, key, ids), reference));
        } catch (ApexBankException failure) {
            throw phoneConfirmation(failure);
        }
        upis.retireForReplacement(prepared.customer(), prepared.defaultUpi().upiId());
        customers.replaceLockedMobileNumber(actor.userId(), prepared.customer(), proposal.mobileNumber());
        UUID replacement = upis.createReplacement(prepared.customer(), prepared.eligibleAccount());
        audit.recordActorOutcome(actor.userId(), "CUSTOMER", prepared.branch(), "CUSTOMER_MOBILE_NUMBER_REPLACED",
                "CUSTOMER", prepared.customer().toString(),
                AuditCommunication.user(NotificationType.MOBILE_CHANGED, actor.userId(), prepared.customer()));
        return new Result(replacement, prepared.eligibleAccount(), removed);
    }

    private CustomerIdentityService.AccountCustomer lockOwner(AuthenticatedIdentity actor) {
        identities.lockEligibleCustomer(actor);
        return customers.lockAccountCustomer(actor.userId()).orElseThrow(() ->
                new ApexBankException("AUTHENTICATION_FAILED", HttpStatus.UNAUTHORIZED, "Authentication failed."));
    }

    private Prepared prepare(CustomerIdentityService.AccountCustomer owner, Proposal proposal) {
        if (owner.phoneNumber().equals(proposal.mobileNumber())) {
            throw invalidNumber();
        }
        if (customers.existsByPhoneNumber(proposal.mobileNumber())) {
            throw alreadyInUse();
        }

        UUID customer = owner.customerId();
        var observed = upis.observeReplacement(customer, owner.phoneNumber());
        var accountIds = new HashSet<UUID>();
        if (observed.accountId() != null) {
            accountIds.add(observed.accountId());
        }
        // Older instructions can still refer to the account mapped before a remap.
        payments.observeSourceInstructions(customer, observed.upiId()).stream().map(SourceInstruction::getSourceAccountId)
                .forEach(accountIds::add);
        var locked = accountIds.isEmpty() ? List.<Account>of() : accounts.lockOwnedAccounts(customer, accountIds);
        upis.lockReplacement(customer, owner.phoneNumber(), observed);

        var current = payments.observeSourceInstructions(customer, observed.upiId());
        if (current.stream().anyMatch(instruction -> !accountIds.contains(instruction.getSourceAccountId()))) {
            throw new ApexBankException("CONCURRENT_PROFILE_CHANGE", HttpStatus.CONFLICT,
                    "The payment address changed. Start a fresh verification.");
        }
        var original = locked.stream().filter(account -> account.getId().equals(observed.accountId()))
                .findFirst().orElse(null);
        UUID eligible = original != null && original.getStatus() == Account.Status.ACTIVE ? original.getId() : null;
        return new Prepared(customer, observed, eligible, original == null ? null : original.getBranchId(), current);
    }

    private static String generation(Prepared prepared, Proposal proposal, String key, List<UUID> schedules) {
        var mapping = prepared.defaultUpi();
        var binding = RequestFingerprint.builder("MobileNumberReplacementBinding")
                .uuid("customerId", prepared.customer()).uuid("defaultUpiId", mapping.upiId())
                .text("mappingRevision", mapping.updatedAt().toString())
                .text("proposal", proposal.fingerprint().digest()).text("keyDigest", IdempotencyService.digestKey(key));
        if (mapping.accountId() != null) {
            binding.uuid("accountId", mapping.accountId());
        }
        return binding.build().digest() + ":" + schedules.stream().map(UUID::toString).sorted().collect(Collectors.joining(","));
    }

    private void requireConsent(int count, boolean confirmed) {
        try {
            schedules.requireSourceDeletionConsent(count, confirmed);
        } catch (ApexBankException failure) {
            throw phoneConfirmation(failure);
        }
    }

    private static ApexBankException phoneConfirmation(ApexBankException failure) {
        if (!CONFIRMATION.equals(failure.getErrorCode())) {
            return failure;
        }
        return new ApexBankException("SCHEDULED_PAYMENT_CONFIRMATION_REQUIRED", HttpStatus.CONFLICT,
                "Replacing this number removes outgoing scheduled payments using its default UPI. Confirm deletion to proceed.",
                failure.getDetails());
    }

    private static ApexBankException invalidNumber() {
        return new ApexBankException("INVALID_MOBILE_NUMBER", HttpStatus.BAD_REQUEST,
                "Provide a different ten-digit simulated mobile number starting with 6, 7, 8 or 9.");
    }

    private static ApexBankException alreadyInUse() {
        return new ApexBankException("MOBILE_NUMBER_ALREADY_IN_USE", HttpStatus.CONFLICT,
                "This mobile number is already in use.");
    }

    public record Proposal(String mobileNumber, boolean confirmScheduledPaymentDeletion) {
        public Proposal {
            try {
                mobileNumber = CustomerIdentityService.validateMobileNumber(mobileNumber);
            } catch (IllegalArgumentException invalid) {
                throw invalidNumber();
            }
        }

        RequestFingerprint fingerprint() {
            return RequestFingerprint.builder("MobileNumberReplacementProposal").text("mobileNumber", mobileNumber)
                    .bool("confirmScheduledPaymentDeletion", confirmScheduledPaymentDeletion).build();
        }

        @Override
        public String toString() {
            return "MobileNumberProposal[REDACTED]";
        }
    }

    public record Verification(String status, UUID challengeId, Instant expiresAt, int affectedScheduledPaymentCount,
                               @JsonUnwrapped OtpChallengeTiming timing) {}

    public record Result(UUID defaultUpiId, UUID accountId, int deletedScheduledPaymentCount) {}

    private record Prepared(UUID customer, ReplacementMapping defaultUpi, UUID eligibleAccount, UUID branch,
                            List<SourceInstruction> instructions) {}
}
