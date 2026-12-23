package com.apexbank.modules.account.application.scheduled;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.quotation.PaymentQuotes;
import com.apexbank.modules.account.application.quotation.PaymentQuotes.Quote;
import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.domain.ScheduledPayment;
import com.apexbank.modules.account.domain.ScheduledPayment.Party;
import com.apexbank.modules.account.domain.ScheduledPayment.Status;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentReadStore;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentViews.Page;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentViews.View;
import com.apexbank.modules.account.infrastructure.persistence.ScheduledPaymentRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.auth.application.otp.UpiPinOperations.PaymentProof;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.BankConfigurationService.ScheduledPaymentPolicies;
import com.apexbank.modules.configuration.application.BankConfigurationService.TransferPolicies;
import com.apexbank.modules.finance.application.central.TransferFunds;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.upi.application.UpiRecipients;
import com.apexbank.modules.upi.application.UpiRecipients.Address;
import com.apexbank.modules.upi.application.UpiRecipients.Kind;
import com.apexbank.modules.upi.application.UpiRecipients.LockedMapping;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.auth.application.otp.CustomerAccountOtp.TransferIntent.SCHEDULED_PAYMENT;

@Service
@RequiredArgsConstructor
public class ScheduledPayments {
    private static final String CREATE = "SCHEDULED_PAYMENT_CREATION";
    private static final Duration RETENTION = Duration.ofDays(1);

    private final AccountAccess access;
    private final ExecuteAccountTransfer transfers;
    private final AccountExpiry time;
    private final ScheduledPaymentRepository payments;
    private final ScheduledPaymentReadStore reads;
    private final UpiRecipients upis;
    private final BankConfigurationService configuration;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final JsonMapper json;
    private final PlatformTransactionManager transactions;
    private final AccountReadStore accountReads;
    private final PaymentQuotes quotes;

    @Transactional
    public Quote quote(AuthenticatedIdentity actor, UUID sourceAccount, String sourceUpi, Address recipient,
                       BigDecimal amount, Instant scheduledAt, String remark) {
        UUID customer = access.lockCustomer(actor);
        var request = instruction(sourceAccount, sourceUpi, recipient, amount, scheduledAt, remark);
        var prepared = prepare(customer, request);
        String recipientName = recipientName(prepared);
        return quotes.issue(actor.userId(), prepared.quoteBinding(request, recipientName), request.amount(),
                prepared.rules().upi().fee(), recipientName, null);
    }

    public Submission create(AuthenticatedIdentity actor, UUID sourceAccount, String sourceUpi, Address recipient,
                             BigDecimal amount, Instant scheduledAt, String remark, String pin, String key,
                             UUID challenge, String clientIp) {
        return create(actor, sourceAccount, sourceUpi, recipient, amount, scheduledAt, remark, pin, key, challenge, clientIp, null);
    }

    public Submission create(AuthenticatedIdentity actor, UUID sourceAccount, String sourceUpi, Address recipient,
                             BigDecimal amount, Instant scheduledAt, String remark, String pin, String key,
                             UUID challenge, String clientIp, UUID quoteId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Scheduled payment creation owns its transaction");
        }
        String keyDigest = IdempotencyService.digestKey(key);
        var request = instruction(sourceAccount, sourceUpi, recipient, amount, scheduledAt, remark);
        var fingerprint = PaymentQuotes.forSubmission(request.fingerprint(), quoteId);
        var scope = IdempotencyService.Scope.authenticated(actor.userId(), CREATE);
        var proof = transfers.authenticateScheduledPayment(actor, pin);
        try {
            return new TransactionTemplate(transactions).execute(tx -> {
                UUID customer = access.lockCustomer(actor);
                transfers.revalidateUpiPayment(actor, proof);
                var result = idempotency.executeWithSnapshotResult(scope, key, fingerprint, RETENTION,
                        () -> createAuthorized(actor, customer, request, fingerprint, key, keyDigest, proof, challenge, quoteId));
                return new Created(view(result.snapshot()), result.replayed());
            });
        } catch (ChallengeRequired required) {
            try {
                var pending = require(otp).startTransfer(actor, sourceAccount, required.binding, key, clientIp,
                        SCHEDULED_PAYMENT, () -> {
                            transfers.revalidateUpiPayment(actor, proof);
                            idempotency.replaySnapshot(scope, key, fingerprint).ifPresent(result -> {
                                throw new CreationCompleted(result);
                            });
                        });
                return new NeedsVerification(new Challenge("SECOND_FACTOR_REQUIRED", pending.challengeId(), pending.expiresAt(), pending.timing()));
            } catch (CreationCompleted completed) {
                return new Created(view(completed.snapshot), true);
            }
        }
    }

    private Instruction instruction(UUID sourceAccount, String sourceUpi, Address recipient, BigDecimal amount,
                                    Instant scheduledAt, String remark) {
        var sourceAddress = upis.address(sourceUpi, Kind.UPI);
        if (scheduledAt == null || !scheduledAt.equals(scheduledAt.truncatedTo(ChronoUnit.MICROS))) {
            throw error("SCHEDULE_TIME_INVALID", HttpStatus.BAD_REQUEST, "Scheduled time must have at most microsecond precision.");
        }
        return new Instruction(sourceAccount, sourceAddress, recipient, positive(amount), scheduledAt, normalizeRemark(remark));
    }

    private PreparedPayment prepare(UUID customer, Instruction request) {
        var policies = configuration.getScheduledPaymentPolicies();
        if (request.amount().value().compareTo(policies.maximumAmount().value()) > 0) {
            throw limitExceeded();
        }
        var sourceMapping = upis.findMapping(request.source())
                .filter(row -> request.account().equals(row.accountId())).orElseThrow(ScheduledPayments::sourceUpiInvalid);
        var destinationMapping = upis.findMapping(request.recipient()).orElseThrow(ScheduledPayments::recipientUnavailable);
        UUID receiverId = destinationMapping.accountId();
        if (request.account().equals(receiverId)) {
            throw error("SELF_TRANSFER_NOT_ALLOWED", HttpStatus.BAD_REQUEST, "Select a different destination account.");
        }
        var locked = transfers.lockAccounts(request.account(), receiverId, customer, true);
        var source = locked.stream().filter(a -> request.account().equals(a.getId()) && customer.equals(a.getCustomerId()))
                .findFirst().orElseThrow(ScheduledPayments::sourceUnavailable);
        var receiver = locked.stream().filter(a -> receiverId.equals(a.getId()))
                .findFirst().orElseThrow(ScheduledPayments::recipientUnavailable);
        var mappings = upis.lockScheduledMappings(sourceMapping.upiId(), destinationMapping.upiId());
        var sourceUpi = mappings.stream().filter(m -> m.matches(sourceMapping.upiId(), source.getId(), customer,
                request.source().lookup())).findFirst().orElseThrow(ScheduledPayments::sourceUpiInvalid);
        String phone = request.recipient().kind() == Kind.PHONE ? request.recipient().input() : null;
        var receiverUpi = mappings.stream().filter(m -> m.matches(destinationMapping.upiId(), receiver.getId(),
                        receiver.getCustomerId(), request.recipient().lookup()) && (phone == null || m.defaultPhone()))
                .findFirst().orElseThrow(ScheduledPayments::recipientUnavailable);
        if (phone != null && !reads.matchesCustomerPhone(receiver.getCustomerId(), phone)) {
            throw recipientUnavailable();
        }
        Instant now = time.now();
        if (!eligible(source, now)) {
            throw sourceUnavailable();
        }
        if (!eligible(receiver, now)) {
            throw recipientUnavailable();
        }
        validateTime(request.scheduledAt(), now, policies);
        if (payments.countOutstanding(customer, now) >= policies.maximumCount()) {
            throw limitExceeded();
        }

        var rules = configuration.getTransferPolicies();
        TransferFunds.requireAmountAllowed(request.amount(), rules, rules.upi().maximum());
        Money fee = rules.upi().fee();
        try {
            request.amount().add(fee);
        } catch (IllegalArgumentException overflow) {
            throw limitExceeded();
        }
        return new PreparedPayment(source, receiver, sourceUpi, receiverUpi, phone, policies, rules);
    }

    private String recipientName(PreparedPayment payment) {
        return accountReads.transferIdentity(payment.receiver().getId()).accountHolderName();
    }

    private Snapshot createAuthorized(AuthenticatedIdentity actor, UUID customer, Instruction request,
                                      RequestFingerprint fingerprint, String key, String keyDigest,
                                      PaymentProof proof, UUID challenge, UUID quoteId) {
        var prepared = prepare(customer, request);
        var source = prepared.source();
        var receiver = prepared.receiver();
        var sourceUpi = prepared.sourceUpi();
        var receiverUpi = prepared.receiverUpi();
        UUID receiverId = receiver.getId();
        var rules = prepared.rules();
        Money fee = rules.upi().fee();
        var quoteBinding = quoteId == null ? null : prepared.quoteBinding(request, recipientName(prepared));
        if (quoteId != null) {
            quotes.requireCurrent(quoteId, actor.userId(), quoteBinding, request.amount(), fee);
        }

        var otpService = require(otp);
        boolean otpRequired = challenge != null || request.amount().value().compareTo(rules.otpThreshold().value()) > 0
                || otpService.hasActiveTransferChallenge(actor.userId(), key, SCHEDULED_PAYMENT);
        if (otpRequired) {
            var binding = RequestFingerprint.builder("ScheduledPaymentAuthorization")
                    .text("instruction", fingerprint.digest()).text("key", keyDigest)
                    .uuid("user", actor.userId()).uuid("customer", customer)
                    .uuid("sourceUpi", sourceUpi.upiId()).uuid("receiver", receiver.getCustomerId())
                    .uuid("receiverUpi", receiverUpi.upiId()).uuid("receiverAccount", receiverId)
                    .decimal("fee", fee.value()).longValue("authRevision", proof.authRevision())
                    .uuid("pinRevision", proof.revision()).build();
            if (challenge == null) {
                throw new ChallengeRequired(binding);
            }
            try {
                transfers.authorizeScheduledPayment(actor, source.getId(), binding, key, challenge);
            } catch (ApexBankException rejected) {
                if ("STRONG_AUTHENTICATION_REQUIRED".equals(rejected.getErrorCode())) {
                    throw new ChallengeRequired(binding);
                }
                throw rejected;
            }
        }

        Instant now = time.now();
        validateTime(request.scheduledAt(), now, prepared.policies());
        if (quoteId != null) {
            quotes.consume(quoteId, actor.userId(), quoteBinding, request.amount(), fee);
        }
        var row = payments.saveAndFlush(ScheduledPayment.create(actor.userId(),
                new Party(customer, source.getId(), sourceUpi.upiId(), sourceUpi.address()),
                new Party(receiver.getCustomerId(), receiverId, receiverUpi.upiId(), receiverUpi.address()),
                prepared.phone(), request.amount(), fee, request.remark(), proof.revision(), proof.authRevision(),
                otpRequired, request.scheduledAt(), now));
        audit.recordActorOutcome(actor.userId(), actor.role(), source.getBranchId(),
                "SCHEDULED_PAYMENT_CREATED", "SCHEDULED_PAYMENT", row.getId().toString(),
                AuditCommunication.user(NotificationType.SCHEDULE_CREATED, actor.userId(), row.getId()));
        var view = new View(row.getId(), row.getStatus(), row.getSourceAccountId(), row.getSourceUpiSnapshot(),
                row.getReceiverUpiSnapshot(), row.getReceiverAccountId(), row.getAmount(), row.getRemark(),
                row.getScheduledAt(), row.getExecutionDeadline(), row.getCreatedAt());
        return new Snapshot(row.getId(), json.writeValueAsString(view));
    }

    private static void validateTime(Instant scheduled, Instant now,
                                     BankConfigurationService.ScheduledPaymentPolicies policies) {
        if (scheduled.isBefore(now.plus(policies.minimumLead())) || scheduled.isAfter(now.plus(policies.maximumLead()))) {
            throw error("SCHEDULE_TIME_INVALID", HttpStatus.BAD_REQUEST, "Scheduled time is outside the allowed range.");
        }
    }

    public Challenge verify(AuthenticatedIdentity actor, UUID challenge, String code, String ip) {
        return require(otp).verifyTransfer(actor, challenge, code, ip, SCHEDULED_PAYMENT);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View get(AuthenticatedIdentity actor, UUID id) {
        return reads.findOwned(access.requireReadableCustomer(actor), id).orElseThrow(ScheduledPayments::notFound);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuthenticatedIdentity actor, Status status, UUID source, LocalDate from, LocalDate to,
                     int page, int size) {
        if (page < 0 || size < 1 || size > 100 || from != null && to != null && from.isAfter(to)) {
            throw error("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid scheduled payment filters.");
        }
        return reads.list(access.requireReadableCustomer(actor), status, source, from, to, page, size);
    }

    @Transactional
    public void cancel(AuthenticatedIdentity actor, UUID id) {
        UUID customer = access.lockCustomer(actor);
        var row = payments.lockOwned(id, customer).orElseThrow(ScheduledPayments::notFound);
        if (row.getStatus() != Status.SCHEDULED || time.now().isAfter(row.getExecutionDeadline())) {
            throw error("SCHEDULE_NOT_CANCELLABLE", HttpStatus.CONFLICT, "The scheduled payment is no longer cancellable.");
        }
        payments.delete(row);
        audit.recordActorOutcome(actor.userId(), actor.role(), null,
                "SCHEDULED_PAYMENT_CANCELLED", "SCHEDULED_PAYMENT", id.toString(),
                AuditCommunication.user(NotificationType.SCHEDULE_REMOVED, actor.userId(), id));
    }

    static boolean eligible(Account account, Instant now) {
        return account.eligibleForTransferAt(now);
    }

    private View view(Snapshot snapshot) {
        return json.readValue(snapshot.payload(), View.class);
    }

    private static String normalizeRemark(String remark) {
        if (remark == null) {
            return null;
        }
        if (remark.length() > 500 || remark.codePoints().anyMatch(c -> Character.isISOControl(c)
                || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
            throw error("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid scheduled payment remark.");
        }
        return remark.isBlank() ? null : remark.strip();
    }

    private static Money positive(BigDecimal amount) {
        try {
            return Money.positive(amount);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw error("INVALID_TRANSFER_AMOUNT", HttpStatus.BAD_REQUEST, "A positive cent-exact amount is required.");
        }
    }

    private static <T> T require(ObjectProvider<T> provider) {
        T service = provider.getIfAvailable();
        if (service == null) {
            throw error("SCHEDULED_PAYMENT_AUTHORIZATION_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Scheduled payment authorization is temporarily unavailable.");
        }
        return service;
    }

    private static ApexBankException notFound() {
        return error("SCHEDULE_NOT_FOUND", HttpStatus.NOT_FOUND, "Scheduled payment not found.");
    }

    private static ApexBankException sourceUnavailable() {
        return error("SOURCE_ACCOUNT_NOT_ELIGIBLE", HttpStatus.CONFLICT, "The source account is unavailable.");
    }

    private static ApexBankException sourceUpiInvalid() {
        return error("SOURCE_UPI_INVALID", HttpStatus.CONFLICT, "The source UPI is unavailable for this account.");
    }

    private static ApexBankException recipientUnavailable() {
        return error("RECIPIENT_NOT_FOUND", HttpStatus.NOT_FOUND, "The recipient is unavailable.");
    }

    private static ApexBankException limitExceeded() {
        return error("SCHEDULE_LIMIT_EXCEEDED", HttpStatus.CONFLICT, "A scheduled payment limit was exceeded.");
    }

    private static ApexBankException error(String code, HttpStatus status, String message) {
        return new ApexBankException(code, status, message);
    }

    public sealed interface Submission permits Created, NeedsVerification {}
    public record Created(View payment, boolean replayed) implements Submission {}
    public record NeedsVerification(Challenge challenge) implements Submission {}

    private record Instruction(UUID account, Address source, Address recipient, Money amount, Instant scheduledAt,
                               String remark) {
        RequestFingerprint fingerprint() {
            var input = RequestFingerprint.builder(CREATE).uuid("sourceAccount", account)
                    .text("sourceUpi", source.input()).text("recipientType", recipient.kind().name())
                    .text("recipient", recipient.input()).decimal("amount", amount.value())
                    .text("scheduledAt", scheduledAt.toString());
            return (remark == null ? input.absent("remark") : input.text("remark", remark)).build();
        }
    }

    private record PreparedPayment(Account source, Account receiver, LockedMapping sourceUpi, LockedMapping receiverUpi,
                                   String phone, ScheduledPaymentPolicies policies, TransferPolicies rules) {
        RequestFingerprint quoteBinding(Instruction request, String recipientName) {
            return RequestFingerprint.builder("ScheduledPaymentQuote").text("request", request.fingerprint().digest())
                    .uuid("payer", source.getCustomerId()).uuid("sourceUpi", sourceUpi.upiId())
                    .uuid("recipient", receiver.getCustomerId()).uuid("receiverAccount", receiver.getId())
                    .uuid("receiverUpi", receiverUpi.upiId()).text("recipientName", recipientName).build();
        }
    }

    private static final class ChallengeRequired extends RuntimeException {
        private final RequestFingerprint binding;

        ChallengeRequired(RequestFingerprint binding) {
            this.binding = binding;
        }
    }

    private static final class CreationCompleted extends RuntimeException {
        private final Snapshot snapshot;

        CreationCompleted(Snapshot snapshot) {
            this.snapshot = snapshot;
        }
    }
}
