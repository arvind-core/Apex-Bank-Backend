package com.apexbank.modules.account.api.transfer;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer.Finalized;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer.NeedsVerification;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer.Submission;
import com.apexbank.modules.account.application.transfer.ReadTransactions;
import com.apexbank.modules.finance.application.history.TransactionHistory;
import com.apexbank.modules.finance.application.history.TransactionHistory.Direction;
import com.apexbank.modules.finance.application.history.TransactionHistory.Query;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.finance.application.history.TransactionHistory.State;
import com.apexbank.modules.upi.application.UpiRecipients;
import com.apexbank.modules.upi.application.UpiRecipients.Kind;
import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess;
import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess.Metadata;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.fasterxml.jackson.annotation.JsonInclude;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.account.api.AccountPaymentRequest.ifsc;
import static com.apexbank.modules.account.api.AccountPaymentRequest.invalid;
import static com.apexbank.modules.account.api.AccountPaymentRequest.number;
import static com.apexbank.modules.account.api.AccountPaymentRequest.optionalText;
import static com.apexbank.modules.account.api.AccountPaymentRequest.payload;
import static com.apexbank.modules.account.api.AccountPaymentRequest.paymentPayload;
import static com.apexbank.modules.account.api.AccountPaymentRequest.quoteId;
import static com.apexbank.modules.account.api.AccountPaymentRequest.text;
import static com.apexbank.modules.account.api.AccountPaymentRequest.uuid;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class TransfersController {
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private static final String TRANSFERS = "/api/v1/transfers";
    private static final String HISTORY = "/api/v1/transactions";
    private static final Set<String> FILTERS = Set.of("accountId", "direction", "transferMethod", "transactionType",
            "status", "from", "to", "page", "pageSize");

    private final ExecuteAccountTransfer transfers;
    private final ReadTransactions history;
    private final UpiRecipients upiRecipients;
    private final JsonMapper json;
    private final Environment environment;
    private final ProfilePhotoAccess profilePhotos;

    @PostMapping(path = TRANSFERS + "/verify-recipient", consumes = JSON, produces = JSON)
    ResponseEntity<Verification> verifyRecipient(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                  HttpServletRequest request, InputStream input) {
        var body = payload(json, request, input, Set.of("transferMethod", "accountNumber", "ifsc", "upiAddress", "phoneNumber"));
        String method = text(body, "transferMethod");
        var recipient = switch (method) {
            case "ACCOUNT_IFSC" -> {
                if (body.size() != 3) {
                    throw invalid();
                }
                var verified = transfers.verifyRecipient(actor, number(body, "accountNumber"), ifsc(body, "ifsc"));
                yield new VerifiedRecipient(verified.accountNumber(), verified.ifsc(), null, null,
                        verified.accountHolderName(), null);
            }
            case "UPI", "PHONE" -> {
                if (body.size() != 2) {
                    throw invalid();
                }
                Kind kind = Kind.valueOf(method);
                var address = upiRecipients.address(text(body, kind == Kind.UPI ? "upiAddress" : "phoneNumber"), kind);
                if (kind == Kind.UPI) {
                    String holder = transfers.verifyRecipient(actor, address);
                    yield new VerifiedRecipient(null, null, address.input(), null, holder, null);
                }
                var verified = transfers.verifyPhoneRecipient(actor, address);
                var photo = AuthHttpActivation.customerProfile(environment)
                        ? profilePhotos.phone(actor, verified.customer(), verified.revision(), verified.mapping())
                        : Metadata.unavailable();
                yield new VerifiedRecipient(null, null, null, address.input(), verified.name(), photo);
            }
            default -> throw invalid();
        };
        return response(HttpStatus.OK, new Verification(method, true, recipient));
    }

    @PostMapping(path = TRANSFERS + "/account-ifsc", consumes = JSON, produces = JSON)
    ResponseEntity<?> accountIfsc(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                  InputStream input) {
        return accountIfsc(actor, request, input, false);
    }

    @PostMapping(path = TRANSFERS + "/account-ifsc/quote", consumes = JSON, produces = JSON)
    ResponseEntity<?> quoteAccountIfsc(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                       InputStream input) {
        return accountIfsc(actor, request, input, true);
    }

    private ResponseEntity<?> accountIfsc(AuthenticatedIdentity actor, HttpServletRequest request, InputStream input,
                                          boolean quote) {
        var body = paymentPayload(json, request, input, Set.of("sourceAccountId", "destinationAccountNumber", "destinationIfsc",
                "amount", "remark", "beneficiaryId"), quote, false);
        if (body.has("beneficiaryId")) {
            if (body.has("destinationAccountNumber") || body.has("destinationIfsc")) {
                throw invalid();
            }
            return transfer(actor, request, body, quote, Method.ACCOUNT_IFSC, null, uuid(text(body, "beneficiaryId")), null, null);
        }
        return transfer(actor, request, body, quote, Method.ACCOUNT_IFSC, null, null,
                number(body, "destinationAccountNumber"), ifsc(body, "destinationIfsc"));
    }

    @PostMapping(path = TRANSFERS + "/own-account", consumes = JSON, produces = JSON)
    ResponseEntity<?> ownAccount(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                  InputStream input) {
        return ownAccount(actor, request, input, false);
    }

    @PostMapping(path = TRANSFERS + "/own-account/quote", consumes = JSON, produces = JSON)
    ResponseEntity<?> quoteOwnAccount(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                      InputStream input) {
        return ownAccount(actor, request, input, true);
    }

    private ResponseEntity<?> ownAccount(AuthenticatedIdentity actor, HttpServletRequest request, InputStream input,
                                          boolean quote) {
        var body = paymentPayload(json, request, input, Set.of("sourceAccountId", "destinationAccountId", "amount", "remark"),
                quote, false);
        return transfer(actor, request, body, quote, Method.OWN_ACCOUNT, uuid(text(body, "destinationAccountId")), null, null, null);
    }

    @PostMapping(path = TRANSFERS + "/upi", consumes = JSON, produces = JSON)
    ResponseEntity<?> payUpi(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request, InputStream input) {
        return payAddress(actor, request, input, Kind.UPI, "destinationUpiAddress", false);
    }

    @PostMapping(path = TRANSFERS + "/phone", consumes = JSON, produces = JSON)
    ResponseEntity<?> payPhone(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request, InputStream input) {
        return payAddress(actor, request, input, Kind.PHONE, "destinationPhoneNumber", false);
    }

    @PostMapping(path = TRANSFERS + "/upi/quote", consumes = JSON, produces = JSON)
    ResponseEntity<?> quoteUpi(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request, InputStream input) {
        return payAddress(actor, request, input, Kind.UPI, "destinationUpiAddress", true);
    }

    @PostMapping(path = TRANSFERS + "/phone/quote", consumes = JSON, produces = JSON)
    ResponseEntity<?> quotePhone(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request, InputStream input) {
        return payAddress(actor, request, input, Kind.PHONE, "destinationPhoneNumber", true);
    }

    private ResponseEntity<?> payAddress(AuthenticatedIdentity actor, HttpServletRequest request, InputStream input,
                                         Kind kind, String destinationField, boolean quote) {
        var body = paymentPayload(json, request, input, Set.of("sourceAccountId", destinationField, "amount", "remark"),
                quote, true);
        if (quote) {
            var address = upiRecipients.address(text(body, destinationField), kind);
            return response(HttpStatus.OK, transfers.quote(actor, uuid(text(body, "sourceAccountId")), null, null, null, null,
                    address, Method.UPI, amount(body), optionalText(body, "remark")));
        }
        var payment = paymentInput(request, body);
        var address = upiRecipients.address(text(body, destinationField), kind);
        return submitted(transfers.submitUpi(actor, payment.sourceId(), address, payment.amount(), payment.remark(),
                text(body, "upiPin"), payment.key(), payment.proof(), payment.clientIp(), quoteId(body)));
    }

    @PostMapping(path = TRANSFERS + "/challenges/{challengeId}/verify", consumes = JSON, produces = JSON)
    ResponseEntity<?> verifyOtp(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String challengeId,
                                HttpServletRequest request, InputStream input) {
        var body = payload(json, request, input, Set.of("code"));
        return response(HttpStatus.OK, transfers.verifyTransfer(actor, uuid(challengeId), text(body, "code"),
                AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @GetMapping(path = HISTORY, produces = JSON)
    ResponseEntity<TransactionHistory.Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                               @RequestParam MultiValueMap<String, String> params) {
        return response(HttpStatus.OK, history.list(actor, query(params, null)));
    }

    @GetMapping(path = HISTORY + "/{reference}", produces = JSON)
    ResponseEntity<TransactionHistory.Details> details(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String reference, @RequestParam MultiValueMap<String, String> params) {
        if (!params.isEmpty() || reference.length() > 64) {
            throw invalid();
        }
        return response(HttpStatus.OK, history.get(actor, reference));
    }

    @GetMapping(path = "/api/v1/accounts/{accountId}/transactions", produces = JSON)
    ResponseEntity<TransactionHistory.Page> accountHistory(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String accountId, @RequestParam MultiValueMap<String, String> params) {
        return response(HttpStatus.OK, history.list(actor, query(params, uuid(accountId))));
    }

    private ResponseEntity<?> transfer(AuthenticatedIdentity actor, HttpServletRequest request, JsonNode body, boolean quote,
                                       Method method, UUID destination, UUID beneficiary, String number, String ifsc) {
        if (quote) {
            return response(HttpStatus.OK, transfers.quote(actor, uuid(text(body, "sourceAccountId")), destination, beneficiary,
                    number, ifsc, null, method, amount(body), optionalText(body, "remark")));
        }
        var payment = paymentInput(request, body);
        return submitted(transfers.submit(actor, payment.sourceId(), destination, beneficiary, number, ifsc, method,
                payment.amount(), payment.remark(), payment.key(), payment.proof(), payment.clientIp(), quoteId(body)));
    }

    private PaymentInput paymentInput(HttpServletRequest request, JsonNode body) {
        var amount = amount(body);
        String proof = optionalText(body, "verificationChallengeId");
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        return new PaymentInput(uuid(text(body, "sourceAccountId")), amount, optionalText(body, "remark"),
                keys.size() == 1 ? keys.getFirst() : null, proof == null ? null : uuid(proof),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
    }

    private static BigDecimal amount(JsonNode body) {
        var amount = body.path("amount");
        if (!amount.isNumber()) {
            throw new ApexBankException("INVALID_TRANSFER_AMOUNT", HttpStatus.BAD_REQUEST, "A numeric amount is required.");
        }
        return amount.decimalValue();
    }

    private static ResponseEntity<?> submitted(Submission result) {
        return switch (result) {
            case NeedsVerification pending -> response(HttpStatus.ACCEPTED, pending.challenge());
            case Finalized done -> {
                var receipt = done.receipt();
                yield response("SUCCESS".equals(receipt.status()) ? HttpStatus.CREATED : HttpStatus.CONFLICT,
                        new TransferResponse(receipt.transactionReference(), receipt.status(), receipt.transferMethod(), receipt.amount(),
                                receipt.feeAmount(), receipt.transactionAt(), receipt.remark(), receipt.failureReason(),
                                receipt.sourceAccountId(), receipt.transferMethod() == Method.OWN_ACCOUNT ? receipt.destinationAccountId() : null,
                                receipt.transferMethod() == Method.UPI ? null : receipt.destinationNumber(),
                                receipt.transferMethod() == Method.UPI ? null : receipt.destinationIfsc(), receipt.destinationHolder()));
            }
        };
    }

    private Query query(MultiValueMap<String, String> params, UUID account) {
        if (!FILTERS.containsAll(params.keySet()) || params.values().stream().anyMatch(values -> values.size() != 1)
                || (account != null && params.containsKey("accountId"))) {
            throw invalid();
        }
        String filter = params.getFirst("accountId");
        try {
            return new Query(filter == null ? account : uuid(filter), enumeration(Direction.class, params.getFirst("direction")),
                    enumeration(TransactionHistory.Method.class, params.getFirst("transferMethod")),
                    enumeration(TransactionHistory.Kind.class, params.getFirst("transactionType")),
                    enumeration(State.class, params.getFirst("status")), date(params.getFirst("from")), date(params.getFirst("to")),
                    integer(params.getFirst("page"), 0), integer(params.getFirst("pageSize"), 20));
        } catch (IllegalArgumentException | DateTimeParseException e) {
            throw invalid();
        }
    }

    private static <T extends Enum<T>> T enumeration(Class<T> type, String value) {
        return value == null ? null : Enum.valueOf(type, value);
    }

    private static LocalDate date(String text) {
        if (text == null) {
            return null;
        }
        if (!text.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || text.startsWith("0000")) {
            throw invalid();
        }
        return LocalDate.parse(text);
    }

    private static int integer(String text, int fallback) {
        if (text == null) {
            return fallback;
        }
        if (!text.matches("[0-9]{1,10}")) {
            throw invalid();
        }
        return Integer.parseInt(text);
    }

    private static <T> ResponseEntity<T> response(HttpStatus status, T body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    private record PaymentInput(UUID sourceId, BigDecimal amount, String remark, String key, UUID proof, String clientIp) {}

    record Verification(String transferMethod, boolean verified, VerifiedRecipient recipient) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    record VerifiedRecipient(String accountNumber, String ifsc, String upiAddress, String phoneNumber,
                             String accountHolderName, Metadata profilePhoto) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record TransferResponse(String transactionReference, String status, Method transferMethod, BigDecimal amount,
                            BigDecimal fees, Instant transactionAt, String remark, String failureReason,
                            UUID sourceAccountId, UUID destinationAccountId, String destinationAccountNumber,
                            String destinationIfsc, String accountHolderName) {}
}
