package com.apexbank.modules.account.application.transfer;

import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.account.application.beneficiary.Beneficiaries;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests.Direction;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.application.quotation.PaymentQuotes;
import com.apexbank.modules.account.application.quotation.PaymentQuotes.Quote;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.modules.account.application.query.AccountViews.Recipient;
import com.apexbank.modules.customer.application.photo.PhonePhotoEligibility;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.account.infrastructure.persistence.MoneyRequestStore;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.TransferIntent;
import com.apexbank.modules.auth.application.otp.UpiPinOperations;
import com.apexbank.modules.auth.application.otp.UpiPinOperations.PaymentProof;
import com.apexbank.modules.finance.application.central.TransferFunds;
import com.apexbank.modules.finance.application.central.TransferFunds.AccountSnapshot;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.finance.application.central.TransferFunds.Receipt;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.upi.application.UpiRecipients;
import com.apexbank.modules.upi.application.UpiRecipients.Address;
import com.apexbank.modules.upi.application.UpiRecipients.Mapping;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.shared.notification.NotificationType;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class ExecuteAccountTransfer {
    private static final String OPERATION = "IMMEDIATE_TRANSFER";
    private static final String ACCEPT = "MONEY_REQUEST_ACCEPTANCE";
    private static final Duration RETENTION = Duration.ofDays(1);
    private final AccountAccess access;
    private final Beneficiaries beneficiaries;
    private final AccountRepository accounts;
    private final AccountReadStore reads;
    private final AccountExpiry expiry;
    private final TransferFunds transfer;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final ObjectProvider<CustomerAccountOtp> otp;
    private final ObjectProvider<UpiPinOperations> pins;
    private final UpiRecipients upiRecipients;
    private final PlatformTransactionManager transactions;
    private final MoneyRequestStore moneyRequests;
    private final PaymentQuotes quotes;

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public Recipient verifyRecipient(AuthenticatedIdentity actor, String number, String ifsc) {
        access.requireReadableCustomer(actor);
        return reads.verifyRecipient(number, ifsc).orElseThrow(ExecuteAccountTransfer::destinationUnavailable);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public String verifyRecipient(AuthenticatedIdentity actor, Address address) {
        access.requireReadableCustomer(actor);
        return reads.eligibleRecipientName(upiRecipients.resolve(address).accountId()).orElseThrow(address::unavailable);
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public VerifiedPhoneRecipient verifyPhoneRecipient(AuthenticatedIdentity actor, Address address) {
        access.requireReadableCustomer(actor);
        var mapping = upiRecipients.resolve(address);
        var recipient = reads.eligiblePhoneRecipient(mapping.accountId(), mapping.upiId()).orElseThrow(address::unavailable);
        return new VerifiedPhoneRecipient(recipient.name(), recipient.customer(), recipient.revision(),
                new PhonePhotoEligibility.Mapping(mapping.upiId(), mapping.accountId(), recipient.mappedAt()));
    }

    public record VerifiedPhoneRecipient(String name, UUID customer, UUID revision,
                                         PhonePhotoEligibility.Mapping mapping) {
        @Override
        public String toString() {
            return "VerifiedPhoneRecipient[REDACTED]";
        }
    }

    @Transactional
    public Receipt execute(AuthenticatedIdentity actor, UUID sourceId, UUID destinationId, Method method,
                           BigDecimal amount, String remark, String key) {
        return finalizeRequest(actor, new Request(sourceId, destinationId, null, null, null, null, method,
                positiveMoney(amount), normalizeRemark(remark)), key, null, false, null, null);
    }

    @Transactional
    public Quote quote(AuthenticatedIdentity actor, UUID sourceId, UUID destinationId, UUID beneficiaryId, String number,
                       String ifsc, Address address, Method method, BigDecimal amount, String remark) {
        UUID customer = access.lockCustomer(actor);
        var request = new Request(sourceId, destinationId, beneficiaryId, number, ifsc, address, method,
                positiveMoney(amount), normalizeRemark(remark));
        var payment = prepare(customer, request, true);
        return issueQuote(actor, payment, request.fingerprint(), null);
    }

    public Submission submit(AuthenticatedIdentity actor, UUID sourceId, UUID destinationId, UUID beneficiaryId, String number,
                             String ifsc, Method method, BigDecimal amount, String remark, String key, UUID proof, String clientIp) {
        return submit(actor, sourceId, destinationId, beneficiaryId, number, ifsc, method, amount, remark, key, proof, clientIp, null);
    }

    public Submission submit(AuthenticatedIdentity actor, UUID sourceId, UUID destinationId, UUID beneficiaryId, String number,
                             String ifsc, Method method, BigDecimal amount, String remark, String key, UUID proof, String clientIp,
                             UUID quoteId) {
        requireStandaloneSubmission();
        var request = new Request(sourceId, destinationId, beneficiaryId, number, ifsc, null, method,
                positiveMoney(amount), normalizeRemark(remark));
        return submit(actor, request, key, proof, clientIp, null, quoteId);
    }

    public Submission submitUpi(AuthenticatedIdentity actor, UUID sourceId, Address destination, BigDecimal amount,
                                String remark, String pin, String key, UUID proof, String clientIp) {
        return submitUpi(actor, sourceId, destination, amount, remark, pin, key, proof, clientIp, null);
    }

    public Submission submitUpi(AuthenticatedIdentity actor, UUID sourceId, Address destination, BigDecimal amount,
                                String remark, String pin, String key, UUID proof, String clientIp, UUID quoteId) {
        requireStandaloneSubmission();
        var request = new Request(sourceId, null, null, null, null, destination, Method.UPI,
                positiveMoney(amount), normalizeRemark(remark));
        IdempotencyService.digestKey(key);
        return submit(actor, request, key, proof, clientIp, pinService().authenticateForPayment(actor, pin), quoteId);
    }

    private Submission submit(AuthenticatedIdentity actor, Request request, String key, UUID proof,
                              String clientIp, PaymentProof pin, UUID quoteId) {
        try {
            Receipt result = new TransactionTemplate(transactions)
                    .execute(tx -> finalizeRequest(actor, request, key, proof, true, pin, quoteId));
            return new Finalized(result);
        } catch (RequiredProof required) {
            return challenge(actor, request.sourceId(), required, key, clientIp, TransferIntent.IMMEDIATE, null);
        } catch (TransientDataAccessException conflict) {
            throw new ApexBankException("CONCURRENT_TRANSFER_CONFLICT", HttpStatus.CONFLICT, "A concurrent change interrupted the transfer.");
        }
    }

    public PaymentProof authenticateScheduledPayment(AuthenticatedIdentity actor, String pin) {
        return pinService().authenticateForPayment(actor, pin);
    }

    public void revalidateUpiPayment(AuthenticatedIdentity actor, PaymentProof proof) {
        pinService().requireCurrentPaymentProof(actor, proof);
    }

    public void authorizeScheduledPayment(AuthenticatedIdentity actor, UUID sourceId, RequestFingerprint binding,
                                          String key, UUID proof) {
        otpService().authorizeTransfer(actor, sourceId, binding, key, proof, true, TransferIntent.SCHEDULED_PAYMENT);
    }

    /** The caller holds the source customer lock. Observe before locking and revalidate mappings afterwards. */
    @Transactional(propagation = Propagation.MANDATORY)
    public List<Account> lockAccounts(UUID sourceId, UUID destinationId, UUID customer, boolean anyDestination) {
        return accounts.lockForTransfer(sourceId, destinationId, customer, anyDestination);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public TransferFunds.ScheduledResult postScheduled(Account source, Account destination, Money amount, String remark,
                                                       Money authorizedFee, boolean otpAuthorized, Instant scheduledAt,
                                                       Instant deadline, Instant now) {
        var instruction = new TransferFunds.Instruction(snapshot(source), snapshot(destination), Method.UPI,
                amount, remark, now);
        return transfer.executeScheduled(instruction, balances(source, destination), authorizedFee, otpAuthorized,
                scheduledAt, deadline, expiry::now);
    }

    public Challenge verifyTransfer(AuthenticatedIdentity actor, UUID challengeId, String code, String ip) {
        return otpService().verifyTransfer(actor, challengeId, code, ip, TransferIntent.IMMEDIATE);
    }

    public Challenge verifyMoneyRequest(AuthenticatedIdentity actor, UUID challengeId, String code, String ip) {
        return otpService().verifyTransfer(actor, challengeId, code, ip, TransferIntent.MONEY_REQUEST);
    }

    @Transactional
    public Quote quoteMoneyRequest(AuthenticatedIdentity actor, UUID requestId, UUID sourceId) {
        UUID payer = access.lockCustomer(actor);
        var acceptance = prepareAcceptance(payer, requestId, sourceId, true);
        return issueQuote(actor, acceptance.payment(), acceptanceFingerprint(actor, requestId, sourceId),
                acceptance.request().validTill());
    }

    public Submission submitMoneyRequest(AuthenticatedIdentity actor, UUID requestId, UUID sourceId,
                                         String pin, String key, UUID proof, String clientIp) {
        return submitMoneyRequest(actor, requestId, sourceId, pin, key, proof, clientIp, null);
    }

    public Submission submitMoneyRequest(AuthenticatedIdentity actor, UUID requestId, UUID sourceId,
                                         String pin, String key, UUID proof, String clientIp, UUID quoteId) {
        requireStandaloneSubmission();
        IdempotencyService.digestKey(key);
        PaymentProof paymentProof = pinService().authenticateForPayment(actor, pin);
        try {
            var result = new TransactionTemplate(transactions).execute(tx ->
                    finalizeMoneyRequest(actor, requestId, sourceId, key, proof, paymentProof, quoteId));
            // An empty result means the transaction removed a request whose destination identity changed.
            return new Finalized(result.orElseThrow(ExecuteAccountTransfer::requesterUpiChanged));
        } catch (RequiredProof required) {
            return challenge(actor, sourceId, required, key, clientIp, TransferIntent.MONEY_REQUEST, paymentProof);
        } catch (TransientDataAccessException conflict) {
            throw new ApexBankException("MONEY_REQUEST_CONCURRENT_CONFLICT", HttpStatus.CONFLICT,
                    "A concurrent change interrupted money request acceptance.");
        }
    }

    private static RequestFingerprint acceptanceFingerprint(AuthenticatedIdentity actor, UUID requestId, UUID sourceId) {
        return RequestFingerprint.builder(ACCEPT).uuid("moneyRequestId", requestId)
                .uuid("sourceAccountId", sourceId).uuid("payerUserId", actor.userId()).build();
    }

    private NeedsVerification challenge(AuthenticatedIdentity actor, UUID sourceId, RequiredProof required, String key,
                                        String clientIp, TransferIntent intent, PaymentProof pin) {
        var challenge = otpService().startTransfer(actor, sourceId, required.fingerprint, key, clientIp, intent, () -> {
            if (pin != null) {
                pinService().requireCurrentPaymentProof(actor, pin);
            }
        });
        return new NeedsVerification(new Challenge("SECOND_FACTOR_REQUIRED", challenge.challengeId(), challenge.expiresAt(), challenge.timing()));
    }

    private Optional<Receipt> finalizeMoneyRequest(AuthenticatedIdentity actor, UUID requestId, UUID sourceId, String key,
                                                  UUID proof, PaymentProof pin, UUID quoteId) {
        UUID payer = access.lockCustomer(actor);
        pinService().requireCurrentPaymentProof(actor, pin);
        var original = acceptanceFingerprint(actor, requestId, sourceId);
        var fingerprint = PaymentQuotes.forSubmission(original, quoteId);
        var replay = idempotency.replayAuthenticated(actor.userId(), ACCEPT, key, fingerprint);
        if (replay.isPresent()) {
            return Optional.of(transfer.read(replay.get().resultReference(), payer));
        }

        var acceptance = prepareAcceptance(payer, requestId, sourceId, false);
        if (acceptance.payment() == null) {
            resolveMoneyRequest(actor, requestId, acceptance.destination(), "MONEY_REQUEST_RECEIVING_UPI_CHANGED");
            return Optional.empty();
        }

        var scope = IdempotencyService.Scope.authenticated(actor.userId(), ACCEPT);
        var payment = acceptance.payment();
        var result = idempotency.execute(scope, key, fingerprint, RETENTION, () ->
                postTransfer(actor, payment, new Authorization(key, proof, fingerprint, pin, TransferIntent.MONEY_REQUEST, true),
                        quoteId, original));
        var receipt = transfer.read(result.resultReference(), payer);
        if ("SUCCESS".equals(receipt.status())) {
            resolveMoneyRequest(actor, requestId, acceptance.destination(), "MONEY_REQUEST_PAID");
        }
        return Optional.of(receipt);
    }

    private Acceptance prepareAcceptance(UUID payer, UUID requestId, UUID sourceId, boolean quoting) {
        var candidate = moneyRequests.find(payer, requestId).filter(row -> payer.equals(row.payer()))
                .orElseThrow(MoneyRequests::notFound);
        MoneyRequests.requireUnexpired(candidate, expiry.now());
        UUID destinationId = candidate.requesterAccount();
        var locked = lockAccounts(sourceId, destinationId, payer, true);
        var source = locked.stream().filter(account -> sourceId.equals(account.getId()) && payer.equals(account.getCustomerId()))
                .findFirst().orElseThrow(ExecuteAccountTransfer::sourceNotFound);
        var destination = locked.stream().filter(account -> destinationId.equals(account.getId())
                        && candidate.requester().equals(account.getCustomerId()))
                .findFirst().orElseThrow(ExecuteAccountTransfer::requesterAccountUnavailable);
        var accountTime = expiry.now();
        if (!eligible(source, accountTime, quoting)) {
            throw sourceUnavailable();
        }
        boolean eligibleDestination = eligible(destination, accountTime, quoting);

        // UPI deletion can lock the request via SET NULL. Acquire the original UPI before locking the request.
        boolean mapped = candidate.requesterUpi() != null && upiRecipients.lockOriginalReceivingMapping(candidate.requester(),
                new Mapping(candidate.requesterUpi(), destinationId), candidate.requesterAddress());
        var request = moneyRequests.lock(payer, requestId, Direction.INCOMING).orElseThrow(MoneyRequests::notFound);
        Instant now = expiry.now();
        MoneyRequests.requireUnexpired(request, now);
        if (!mapped || !Objects.equals(candidate.requesterUpi(), request.requesterUpi())) {
            if (quoting) {
                throw requesterUpiChanged();
            }
            return new Acceptance(request, destination, null);
        }
        if (!eligibleDestination) {
            throw requesterAccountUnavailable();
        }

        var instruction = new TransferFunds.Instruction(snapshot(source), snapshot(destination), Method.UPI,
                Money.positive(request.amount()), request.remark(), now);
        return new Acceptance(request, destination, new PreparedPayment(source, destination, instruction, request.requesterUpi()));
    }

    private void resolveMoneyRequest(AuthenticatedIdentity actor, UUID id, Account destination, String action) {
        moneyRequests.delete(id);
        var type = "MONEY_REQUEST_RECEIVING_UPI_CHANGED".equals(action)
                ? NotificationType.MONEY_REQUEST_RECIPIENT_INVALID : NotificationType.MONEY_REQUEST_RESOLVED;
        audit.recordActorOutcome(actor.userId(), actor.role(), destination.getBranchId(), action, "MONEY_REQUEST",
                id.toString(), AuditCommunication.customer(type, destination.getCustomerId(), id));
    }

    private Receipt finalizeRequest(AuthenticatedIdentity actor, Request request, String key, UUID proof,
                                    boolean allowChallenge, PaymentProof pin, UUID quoteId) {
        UUID customer = access.lockCustomer(actor);
        if (request.method() == Method.UPI) {
            pinService().requireCurrentPaymentProof(actor, pin);
        }
        var original = request.fingerprint();
        var fingerprint = PaymentQuotes.forSubmission(original, quoteId);
        var result = idempotency.execute(IdempotencyService.Scope.authenticated(actor.userId(), OPERATION), key,
                fingerprint, RETENTION, () -> postTransfer(actor, prepare(customer, request, false),
                        new Authorization(key, proof, fingerprint, pin, TransferIntent.IMMEDIATE, allowChallenge),
                        quoteId, original));
        return transfer.read(result.resultReference(), customer);
    }

    private PreparedPayment prepare(UUID customer, Request request, boolean quoting) {
        UUID sourceId = request.sourceId();
        Mapping mapping = request.address() == null ? null : upiRecipients.resolve(request.address());
        UUID destinationId = mapping == null ? resolveDestination(customer, request) : mapping.accountId();
        var locked = lockAccounts(sourceId, destinationId, customer, request.method() != Method.OWN_ACCOUNT);
        var source = locked.stream().filter(a -> a.getId().equals(sourceId) && a.getCustomerId().equals(customer))
                .findFirst().orElseThrow(ExecuteAccountTransfer::sourceNotFound);
        if (sourceId.equals(destinationId)) {
            throw new ApexBankException("SAME_ACCOUNT_TRANSFER", HttpStatus.BAD_REQUEST, "Select a different destination.");
        }
        var destination = locked.stream().filter(a -> a.getId().equals(destinationId)
                        && (request.method() != Method.OWN_ACCOUNT || a.getCustomerId().equals(customer)))
                .findFirst().orElseThrow(request::unavailableDestination);
        var now = expiry.now();
        if (!eligible(source, now, quoting)) {
            throw sourceUnavailable();
        }
        if (!eligible(destination, now, quoting)) {
            throw request.unavailableDestination();
        }
        if (mapping != null) {
            upiRecipients.lockCurrent(request.address(), mapping);
        }
        AccountSnapshot target = snapshot(destination);
        if (request.ifsc() != null && !request.ifsc().equals(target.ifsc())) {
            throw destinationUnavailable();
        }
        var instruction = new TransferFunds.Instruction(snapshot(source), target, request.method(), request.amount(), request.remark(), now);
        return new PreparedPayment(source, destination, instruction, mapping == null ? null : mapping.upiId());
    }

    private Quote issueQuote(AuthenticatedIdentity actor, PreparedPayment payment, RequestFingerprint original, Instant deadline) {
        var instruction = payment.instruction();
        return quotes.issue(actor.userId(), payment.quoteBinding(original), instruction.amount(), transfer.quoteFee(instruction),
                instruction.destination().holderName(), deadline);
    }

    private UUID postTransfer(AuthenticatedIdentity actor, PreparedPayment payment, Authorization auth, UUID quoteId,
                              RequestFingerprint original) {
        var source = payment.source();
        var destination = payment.destination();
        var instruction = payment.instruction();
        var upiId = payment.upiId();
        var bindingForQuote = quoteId == null ? null : payment.quoteBinding(original);
        boolean authorizationRequired = auth.proof() != null || upiId != null
                && otpService().hasActiveTransferChallenge(actor.userId(), auth.key(), auth.intent());
        UUID event = transfer.execute(instruction, balances(source, destination), authorizationRequired, (fee, settle) -> {
            var authorization = RequestFingerprint.builder("TransferAuthorization").text("request", auth.fingerprint().digest())
                    .uuid("destination", destination.getId()).decimal("fee", fee.value());
            if (upiId != null) {
                authorization.uuid("upiIdentity", upiId).uuid("pinRevision", auth.pin().revision());
            }
            var binding = authorization.build();
            if (auth.proof() == null) {
                if (auth.allowChallenge()) {
                    throw new RequiredProof(binding);
                }
                throw new ApexBankException("TRANSFER_AUTHENTICATION_REQUIRED", HttpStatus.FORBIDDEN,
                        "Additional transfer authentication is required.");
            }
            try {
                otpService().authorizeTransfer(actor, source.getId(), binding, auth.key(), auth.proof(), settle, auth.intent());
            } catch (ApexBankException invalidProof) {
                if ("STRONG_AUTHENTICATION_REQUIRED".equals(invalidProof.getErrorCode())) {
                    String code = auth.intent() == TransferIntent.MONEY_REQUEST
                            ? "INVALID_TRANSFER_AUTHENTICATION" : "TRANSFER_AUTHENTICATION_REQUIRED";
                    throw new ApexBankException(code, HttpStatus.FORBIDDEN,
                            "A verified challenge for this transfer is required.");
                }
                throw invalidProof;
            }
        }, quoteId == null ? null : fee -> quotes.requireCurrent(quoteId, actor.userId(), bindingForQuote, instruction.amount(), fee),
                quoteId == null ? null : fee -> quotes.consume(quoteId, actor.userId(), bindingForQuote, instruction.amount(), fee));
        audit.recordActorEvent(actor.userId(), actor.role(), source.getBranchId(), OPERATION,
                "FINANCIAL_TRANSACTION", event.toString());
        return event;
    }

    private UUID resolveDestination(UUID customer, Request request) {
        if (request.destinationId() != null) {
            return request.destinationId();
        }
        if (request.beneficiaryId() != null) {
            return beneficiaries.destination(customer, request.beneficiaryId(), expiry.now());
        }
        return reads.locateByAccountNumber(request.number(), request.ifsc())
                .orElseThrow(ExecuteAccountTransfer::destinationUnavailable);
    }

    private static TransferFunds.AccountBalances balances(Account source, Account destination) {
        return (debit, credit, timestamp) -> {
            source.applyTransferDelta(debit, timestamp);
            destination.applyTransferDelta(credit, timestamp);
        };
    }

    private AccountSnapshot snapshot(Account account) {
        var display = reads.transferIdentity(account.getId());
        return new AccountSnapshot(account.getId(), account.getCustomerId(), account.getBranchId(),
                account.getAccountNumber(), display.ifsc(), display.accountHolderName(), account.balance());
    }

    private CustomerAccountOtp otpService() {
        var service = otp.getIfAvailable();
        if (service == null) {
            throw new ApexBankException("OTP_POLICY_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "Transfer verification is temporarily unavailable.");
        }
        return service;
    }

    private UpiPinOperations pinService() {
        var service = pins.getIfAvailable();
        if (service == null) {
            throw new ApexBankException("UPI_PIN_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                    "UPI PIN verification is temporarily unavailable.");
        }
        return service;
    }

    private static void requireStandaloneSubmission() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("Transfer submission owns its transaction");
        }
    }

    private static Money positiveMoney(BigDecimal amount) {
        try {
            return Money.positive(amount);
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new ApexBankException("INVALID_TRANSFER_AMOUNT", HttpStatus.BAD_REQUEST, "A positive cent-exact transfer amount is required.");
        }
    }

    private static String normalizeRemark(String remark) {
        if (remark == null || remark.isBlank()) {
            return null;
        }
        if (remark.length() > 500 || remark.codePoints().anyMatch(Character::isISOControl)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid transfer remark.");
        }
        return remark.strip();
    }

    private boolean eligible(Account account, Instant now, boolean quoting) {
        if (quoting) {
            return account.eligibleForTransferAt(now);
        }
        expiry.reconcile(account, now);
        return account.getStatus() == Account.Status.ACTIVE;
    }

    private static ApexBankException sourceUnavailable() {
        return new ApexBankException("SOURCE_ACCOUNT_NOT_ELIGIBLE", HttpStatus.CONFLICT, "Source account is unavailable.");
    }

    private static ApexBankException requesterUpiChanged() {
        return new ApexBankException("REQUESTER_UPI_CHANGED", HttpStatus.CONFLICT,
                "The original receiving UPI relationship changed.");
    }

    private static ApexBankException sourceNotFound() {
        return new ApexBankException("SOURCE_ACCOUNT_NOT_FOUND", HttpStatus.NOT_FOUND, "Source account not found.");
    }

    private static ApexBankException requesterAccountUnavailable() {
        return new ApexBankException("REQUESTER_ACCOUNT_UNAVAILABLE", HttpStatus.CONFLICT,
                "The receiving account is unavailable.");
    }

    private static ApexBankException destinationUnavailable() {
        return new ApexBankException("DESTINATION_ACCOUNT_NOT_FOUND", HttpStatus.NOT_FOUND, "Destination account is unavailable.");
    }

    public sealed interface Submission permits Finalized, NeedsVerification {}
    public record Finalized(Receipt receipt) implements Submission {}
    public record NeedsVerification(Challenge challenge) implements Submission {}

    private record Request(UUID sourceId, UUID destinationId, UUID beneficiaryId, String number, String ifsc,
                           Address address, Method method, Money amount, String remark) {
        ApexBankException unavailableDestination() {
            return address == null ? destinationUnavailable() : address.unavailable();
        }

        RequestFingerprint fingerprint() {
            var request = RequestFingerprint.builder(OPERATION).uuid("sourceAccountId", sourceId)
                    .text("method", method.name()).decimal("amount", amount.value());
            if (destinationId != null) {
                request.uuid("destinationAccountId", destinationId);
            } else if (beneficiaryId != null) {
                request.uuid("beneficiaryId", beneficiaryId);
            } else if (address != null) {
                request.text("recipientType", address.kind().name()).text("recipient", address.input());
            } else {
                request.text("destinationAccountNumber", number).text("destinationIfsc", ifsc);
            }
            if (remark == null) {
                request.absent("remark");
            } else {
                request.text("remark", remark);
            }
            return request.build();
        }
    }

    private record Authorization(String key, UUID proof, RequestFingerprint fingerprint, PaymentProof pin,
                                 TransferIntent intent, boolean allowChallenge) {}

    private record Acceptance(MoneyRequestStore.Stored request, Account destination, PreparedPayment payment) {}

    private record PreparedPayment(Account source, Account destination, TransferFunds.Instruction instruction, UUID upiId) {
        RequestFingerprint quoteBinding(RequestFingerprint request) {
            var target = instruction.destination();
            var binding = RequestFingerprint.builder("ImmediatePaymentQuote")
                    .text("request", request.digest()).uuid("payer", source.getCustomerId())
                    .uuid("destination", target.accountId()).uuid("recipient", target.customerId())
                    .text("recipientName", target.holderName());
            if (instruction.remark() == null) {
                binding.absent("remark");
            } else {
                binding.text("remark", instruction.remark());
            }
            if (instruction.method() != Method.UPI) {
                binding.text("ifsc", target.ifsc()).text("accountNumber", target.accountNumber());
            }
            return (upiId == null ? binding.absent("upi") : binding.uuid("upi", upiId)).build();
        }
    }

    private static final class RequiredProof extends RuntimeException {
        private final RequestFingerprint fingerprint;

        RequiredProof(RequestFingerprint fingerprint) {
            this.fingerprint = fingerprint;
        }
    }
}
