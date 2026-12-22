package com.apexbank.modules.account.application.moneyrequest;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.account.infrastructure.persistence.MoneyRequestStore;
import com.apexbank.modules.account.infrastructure.persistence.MoneyRequestStore.Stored;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.customer.application.profile.CustomerProfileIdentity;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.upi.application.UpiRecipients;
import com.apexbank.modules.upi.application.UpiRecipients.Address;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.apexbank.shared.notification.NotificationType;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class MoneyRequests {
    public static final int MAX_EXPIRY_BATCH_SIZE = 100;
    private static final String CREATE = "MONEY_REQUEST_CREATION";
    private static final Duration RETENTION = Duration.ofDays(1);
    private final MoneyRequestStore requests;
    private final AccountAccess access;
    private final AccountRepository accounts;
    private final AccountReadStore accountReads;
    private final CustomerProfileIdentity identities;
    private final CustomerIdentityService customers;
    private final UpiRecipients upis;
    private final AccountExpiry time;
    private final BankConfigurationService configuration;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final JsonMapper json;

    @Transactional
    public View create(AuthenticatedIdentity actor, UUID requesterUpi, Address payer, BigDecimal value,
                       String remark, String key) {
        identities.lockEligibleCustomer(actor);
        UUID requester = customers.findCustomerIdByUserAccountId(actor.userId()).orElseThrow();
        Money amount = positive(value);
        String normalizedRemark = normalizeRemark(remark);
        var builder = RequestFingerprint.builder(CREATE).uuid("requesterUpiId", requesterUpi)
                .text("payerAddressKind", payer.kind().name()).text("payerAddress", payer.input())
                .decimal("amount", amount.value());
        if (normalizedRemark != null) {
            builder.text("remark", normalizedRemark);
        }
        var scope = IdempotencyService.Scope.authenticated(actor.userId(), CREATE);
        var result = idempotency.executeWithSnapshot(scope, key, builder.build(), RETENTION, () -> {
            Stored row = createPending(actor, requester, requesterUpi, payer, amount, normalizedRemark);
            return new Snapshot(row.id(), json.writeValueAsString(view(row, requester, row.createdAt())));
        });
        return json.readValue(result.payload(), View.class);
    }

    private Stored createPending(AuthenticatedIdentity actor, UUID requester, UUID requesterUpi, Address payer,
                                 Money amount, String remark) {
        var receiver = upis.resolveOwnedReceivingMapping(requester, requesterUpi);
        var target = resolvePayer(payer);
        requests.lockParticipants(requester, target.accountId());
        var locked = accounts.lockForMoneyRequest(List.of(receiver.accountId(), target.accountId()));
        var receivingAccount = locked.stream().filter(account -> account.getId().equals(receiver.accountId())
                        && requester.equals(account.getCustomerId())).findFirst().orElseThrow(MoneyRequests::receivingUnavailable);
        var payerAccount = locked.stream().filter(account -> account.getId().equals(target.accountId()))
                .findFirst().orElseThrow(MoneyRequests::payerNotFound);
        UUID payerId = payerAccount.getCustomerId();
        if (requester.equals(payerId)) {
            throw new ApexBankException("MONEY_REQUEST_SELF_REQUEST", HttpStatus.BAD_REQUEST,
                    "Choose a payer who is another customer.");
        }
        var addresses = lockMappings(requester, receiver, payer, target);
        Instant now = time.now();
        if (!eligible(receivingAccount, now)) {
            throw receivingUnavailable();
        }
        if (!eligible(payerAccount, now)) {
            throw payerNotFound();
        }
        String payerName = requests.eligiblePayerName(payerId).orElseThrow(MoneyRequests::payerNotFound);
        String requesterName = accountReads.transferIdentity(receivingAccount.getId()).accountHolderName();
        var row = new Stored(UUID.randomUUID(), requester, payerId, receivingAccount.getId(), requesterUpi,
                addresses.requester(), receivingAccount.getAccountNumber(), requesterName, addresses.payer(),
                payerName, amount.value(), remark, now, now.plus(configuration.getMoneyRequestValidity()));
        requests.insert(row);
        audit.recordActorOutcome(actor.userId(), actor.role(), receivingAccount.getBranchId(),
                "MONEY_REQUEST_CREATED", "MONEY_REQUEST", row.id().toString(),
                AuditCommunication.customer(NotificationType.MONEY_REQUEST_CREATED, payerId, row.id()));
        return row;
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Page list(AuthenticatedIdentity actor, Direction direction, int page, int pageSize) {
        UUID customer = access.requireReadableCustomer(actor);
        Instant now = time.now();
        var result = requests.list(customer, direction, now, page, pageSize);
        return new Page(result.items().stream().map(row -> view(row, customer, now)).toList(),
                page, pageSize, result.total(), Math.ceilDiv(result.total(), pageSize));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public View get(AuthenticatedIdentity actor, UUID id) {
        UUID customer = access.requireReadableCustomer(actor);
        var row = requests.find(customer, id).orElseThrow(MoneyRequests::notFound);
        return view(row, customer, time.now());
    }

    @Transactional
    public void decline(AuthenticatedIdentity actor, UUID id, String key) {
        resolve(actor, id, key, Direction.INCOMING, "MONEY_REQUEST_DECLINE", "MONEY_REQUEST_DECLINED");
    }

    @Transactional
    public void cancel(AuthenticatedIdentity actor, UUID id, String key) {
        resolve(actor, id, key, Direction.OUTGOING, "MONEY_REQUEST_CANCELLATION", "MONEY_REQUEST_CANCELLED");
    }

    private void resolve(AuthenticatedIdentity actor, UUID id, String key, Direction direction,
                         String operation, String action) {
        UUID customer = access.lockCustomer(actor);
        var fingerprint = RequestFingerprint.builder(operation).uuid("moneyRequestId", id).build();
        idempotency.execute(IdempotencyService.Scope.authenticated(actor.userId(), operation), key, fingerprint,
                RETENTION, () -> {
                    var row = requests.lock(customer, id, direction).orElseThrow(MoneyRequests::notFound);
                    requireUnexpired(row, time.now());
                    requests.delete(id);
                    UUID counterparty = direction == Direction.INCOMING ? row.requester() : row.payer();
                    audit.recordActorOutcome(actor.userId(), actor.role(), null, action, "MONEY_REQUEST", id.toString(),
                            AuditCommunication.customer(NotificationType.MONEY_REQUEST_RESOLVED, counterparty, id));
                    return id;
                });
    }

    /** Deletes one batch using PostgreSQL time. Other resolution transactions can finish on locked rows. */
    @Transactional
    public int removeExpiredBatch(int batchSize) {
        validateExpiryBatchSize(batchSize);
        return requests.removeExpiredBatch(time.now(), batchSize);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int removeExpiredBatch(Instant cutoff, int batchSize) {
        validateExpiryBatchSize(batchSize);
        return requests.removeExpiredBatch(cutoff, batchSize);
    }

    private static void validateExpiryBatchSize(int batchSize) {
        if (batchSize < 1 || batchSize > MAX_EXPIRY_BATCH_SIZE) {
            throw new IllegalArgumentException("Invalid money request cleanup batch size");
        }
    }

    public static void requireUnexpired(Stored request, Instant now) {
        if (!now.isBefore(request.validTill())) {
            throw new ApexBankException("MONEY_REQUEST_EXPIRED", HttpStatus.CONFLICT, "Money request has expired.");
        }
    }

    public static ApexBankException notFound() {
        return new ApexBankException("MONEY_REQUEST_NOT_FOUND", HttpStatus.NOT_FOUND, "Money request not found.");
    }

    private UpiRecipients.Mapping resolvePayer(Address payer) {
        try {
            return upis.resolve(payer);
        } catch (ApexBankException unavailable) {
            throw payerLookupError(unavailable);
        }
    }

    private UpiRecipients.RequestAddresses lockMappings(UUID requester, UpiRecipients.Mapping receiver, Address payer,
                                                       UpiRecipients.Mapping target) {
        try {
            return upis.lockRequestMappings(requester, receiver, payer, target);
        } catch (ApexBankException unavailable) {
            throw payerLookupError(unavailable);
        }
    }

    private static ApexBankException payerLookupError(ApexBankException error) {
        return switch (error.getErrorCode()) {
            case "DESTINATION_UPI_NOT_FOUND", "DESTINATION_PHONE_NOT_FOUND" -> payerNotFound();
            default -> error;
        };
    }

    private static boolean eligible(Account account, Instant now) {
        return account.getStatus() == Account.Status.ACTIVE
                || account.getStatus() == Account.Status.SUSPENDED && !account.lifecycleDeadline().isAfter(now);
    }

    private static View view(Stored row, UUID customer, Instant now) {
        boolean outgoing = row.requester().equals(customer);
        return new View(row.id(), "PENDING", outgoing ? Direction.OUTGOING : Direction.INCOMING,
                row.amount(), row.validTill(), now.isBefore(row.validTill()), row.createdAt(),
                new Payer(row.payer(), row.payerName(), row.payerAddress()),
                new Receiver(row.requesterName(), row.requesterAddress(), outgoing ? row.accountNumber() : null),
                row.remark());
    }

    private static Money positive(BigDecimal value) {
        try {
            return Money.positive(value);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw invalidAmount();
        }
    }

    public static ApexBankException invalidAmount() {
        return new ApexBankException("MONEY_REQUEST_INVALID_AMOUNT", HttpStatus.BAD_REQUEST,
                "A positive cent-exact amount is required.");
    }

    private static String normalizeRemark(String remark) {
        if (remark == null) {
            return null;
        }
        if (remark.length() > 500 || remark.codePoints().anyMatch(c -> Character.isISOControl(c)
                || c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid money request remark.");
        }
        return remark.isBlank() ? null : remark.strip();
    }

    private static ApexBankException payerNotFound() {
        return new ApexBankException("MONEY_REQUEST_PAYER_NOT_FOUND", HttpStatus.NOT_FOUND, "Payer is unavailable.");
    }

    private static ApexBankException receivingUnavailable() {
        return new ApexBankException("REQUESTER_ACCOUNT_UNAVAILABLE", HttpStatus.CONFLICT,
                "The receiving account is unavailable.");
    }

    public enum Direction { INCOMING, OUTGOING, BOTH }

    public record Page(List<View> items, int page, int pageSize, long totalElements, long totalPages) {}

    public record View(UUID moneyRequestId, String status, Direction direction, BigDecimal amount, Instant validTill,
                       boolean active, Instant createdAt, Payer payer, Receiver receiver, String remark) {}

    public record Payer(UUID customerId, String displayName, String upiAddress) {}

    public record Receiver(String displayName, String upiAddress,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String accountNumber) {}
}
