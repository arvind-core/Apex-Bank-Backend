package com.apexbank.modules.account.application.transfer;

import com.apexbank.modules.account.application.beneficiary.Beneficiaries;
import com.apexbank.modules.account.application.lifecycle.AccountExpiry;
import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.account.domain.Account;
import com.apexbank.modules.account.infrastructure.persistence.AccountReadStore;
import com.apexbank.modules.account.application.query.AccountViews.Recipient;
import com.apexbank.modules.account.infrastructure.persistence.AccountRepository;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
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
import java.math.BigDecimal;
import java.time.Duration;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@RequiredArgsConstructor
public class ExecuteAccountTransfer {
    private static final String OPERATION = "IMMEDIATE_TRANSFER";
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

    @Transactional
    public Receipt execute(AuthenticatedIdentity actor, UUID sourceId, UUID destinationId, Method method,
                           BigDecimal amount, String remark, String key) {
        return finalizeRequest(actor, new Request(sourceId, destinationId, null, null, null, null, method,
                positiveMoney(amount), normalizeRemark(remark)), key, null, false, null);
    }

    public Submission submit(AuthenticatedIdentity actor, UUID sourceId, UUID destinationId, UUID beneficiaryId, String number, String ifsc,
                             Method method, BigDecimal amount, String remark, String key, UUID proof, String clientIp) {
        requireStandaloneSubmission();
        var request = new Request(sourceId, destinationId, beneficiaryId, number, ifsc, null, method,
                positiveMoney(amount), normalizeRemark(remark));
        return submit(actor, request, key, proof, clientIp, null);
    }

    public Submission submitUpi(AuthenticatedIdentity actor, UUID sourceId, Address destination, BigDecimal amount,
                                String remark, String pin, String key, UUID proof, String clientIp) {
        requireStandaloneSubmission();
        var request = new Request(sourceId, null, null, null, null, destination, Method.UPI,
                positiveMoney(amount), normalizeRemark(remark));
        IdempotencyService.digestKey(key);
        return submit(actor, request, key, proof, clientIp, pinService().authenticateForPayment(actor, pin));
    }

    private Submission submit(AuthenticatedIdentity actor, Request request, String key, UUID proof,
                              String clientIp, PaymentProof pin) {
        try {
            Receipt result = new TransactionTemplate(transactions)
                    .execute(tx -> finalizeRequest(actor, request, key, proof, true, pin));
            return new Finalized(result);
        } catch (RequiredProof required) {
            var challenge = otpService().startTransfer(actor, request.sourceId(), required.fingerprint, key, clientIp);
            return new NeedsVerification(new Challenge("SECOND_FACTOR_REQUIRED", challenge.challengeId(), challenge.expiresAt()));
        } catch (TransientDataAccessException conflict) {
            throw new ApexBankException("CONCURRENT_TRANSFER_CONFLICT", HttpStatus.CONFLICT, "A concurrent change interrupted the transfer.");
        }
    }

    public Challenge verifyTransfer(AuthenticatedIdentity actor, UUID challengeId, String code, String ip) {
        return otpService().verifyTransfer(actor, challengeId, code, ip);
    }

    private Receipt finalizeRequest(AuthenticatedIdentity actor, Request request, String key, UUID proof,
                                    boolean allowChallenge, PaymentProof pin) {
        UUID customer = access.lockCustomer(actor);
        if (request.method() == Method.UPI) {
            pinService().requireCurrentPaymentProof(actor, pin);
        }
        var fingerprint = request.fingerprint();
        var result = idempotency.execute(IdempotencyService.Scope.authenticated(actor.userId(), OPERATION), key,
                fingerprint, RETENTION, () -> post(actor, customer, request, key, proof, allowChallenge, fingerprint, pin));
        return transfer.read(result.resultReference(), customer);
    }

    private UUID post(AuthenticatedIdentity actor, UUID customer, Request request, String key, UUID proof,
                      boolean allowChallenge, RequestFingerprint fingerprint, PaymentProof pin) {
        UUID sourceId = request.sourceId();
        Mapping mapping = request.address() == null ? null : upiRecipients.resolve(request.address());
        UUID destinationId = mapping == null ? resolveDestination(customer, request) : mapping.accountId();
        var locked = accounts.lockForTransfer(sourceId, destinationId, customer, request.method() != Method.OWN_ACCOUNT);
        var source = locked.stream().filter(a -> a.getId().equals(sourceId) && a.getCustomerId().equals(customer))
                .findFirst().orElseThrow(() -> new ApexBankException("SOURCE_ACCOUNT_NOT_FOUND", HttpStatus.NOT_FOUND,
                        "Source account not found."));
        if (sourceId.equals(destinationId)) {
            throw new ApexBankException("SAME_ACCOUNT_TRANSFER", HttpStatus.BAD_REQUEST, "Select a different destination.");
        }
        var destination = locked.stream().filter(a -> a.getId().equals(destinationId)
                        && (request.method() != Method.OWN_ACCOUNT || a.getCustomerId().equals(customer)))
                .findFirst().orElseThrow(request::unavailableDestination);
        var now = expiry.now();
        expiry.reconcile(source, now);
        if (source.getStatus() != Account.Status.ACTIVE) {
            throw new ApexBankException("SOURCE_ACCOUNT_NOT_ELIGIBLE", HttpStatus.CONFLICT, "Source account is unavailable.");
        }
        expiry.reconcile(destination, now);
        if (destination.getStatus() != Account.Status.ACTIVE) {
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
        boolean authorizationRequired = proof != null
                || mapping != null && otpService().hasActiveTransferChallenge(actor.userId(), key);
        UUID event = transfer.execute(instruction, (debit, credit, timestamp) -> {
            source.applyTransferDelta(debit, timestamp);
            destination.applyTransferDelta(credit, timestamp);
        }, authorizationRequired, (fee, settle) -> {
            var authorization = RequestFingerprint.builder("TransferAuthorization").text("request", fingerprint.digest())
                    .uuid("destination", destinationId).decimal("fee", fee.value());
            if (mapping != null) {
                authorization.uuid("upiIdentity", mapping.upiId()).uuid("pinRevision", pin.revision());
            }
            var binding = authorization.build();
            if (proof == null) {
                if (allowChallenge) {
                    throw new RequiredProof(binding);
                }
                throw new ApexBankException("TRANSFER_AUTHENTICATION_REQUIRED", HttpStatus.FORBIDDEN,
                        "Additional transfer authentication is required.");
            }
            try {
                otpService().authorizeTransfer(actor, sourceId, binding, key, proof, settle);
            } catch (ApexBankException invalidProof) {
                if ("STRONG_AUTHENTICATION_REQUIRED".equals(invalidProof.getErrorCode())) {
                    throw new ApexBankException("TRANSFER_AUTHENTICATION_REQUIRED", HttpStatus.FORBIDDEN,
                            "A verified challenge for this transfer is required.");
                }
                throw invalidProof;
            }
        });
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

    private static final class RequiredProof extends RuntimeException {
        private final RequestFingerprint fingerprint;

        RequiredProof(RequestFingerprint fingerprint) {
            this.fingerprint = fingerprint;
        }
    }
}
