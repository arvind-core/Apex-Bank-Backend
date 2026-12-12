package com.apexbank.modules.account.api.transfer;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer.Finalized;
import com.apexbank.modules.account.application.transfer.ExecuteAccountTransfer.NeedsVerification;
import com.apexbank.modules.account.application.transfer.ReadTransactions;
import com.apexbank.modules.finance.application.history.TransactionHistory;
import com.apexbank.modules.finance.application.history.TransactionHistory.Direction;
import com.apexbank.modules.finance.application.history.TransactionHistory.Query;
import com.apexbank.modules.account.application.query.AccountViews.Recipient;
import com.apexbank.modules.finance.application.central.TransferFunds.Method;
import com.apexbank.modules.finance.application.history.TransactionHistory.State;
import com.apexbank.modules.finance.application.history.TransactionHistory.Kind;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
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
import java.util.Locale;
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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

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
    private final JsonMapper json;
    private final Environment environment;

    @PostMapping(path = TRANSFERS + "/verify-recipient", consumes = JSON, produces = JSON)
    ResponseEntity<Verification> verifyRecipient(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                  HttpServletRequest request, InputStream input) {
        var body = payload(request, input, Set.of("transferMethod", "accountNumber", "ifsc"));
        if (!"ACCOUNT_IFSC".equals(text(body, "transferMethod"))) {
            throw invalid();
        }
        return response(HttpStatus.OK, new Verification("ACCOUNT_IFSC", true,
                transfers.verifyRecipient(actor, number(body, "accountNumber"), ifsc(body, "ifsc"))));
    }

    @PostMapping(path = TRANSFERS + "/account-ifsc", consumes = JSON, produces = JSON)
    ResponseEntity<?> accountIfsc(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                  InputStream input) {
        var body = payload(request, input, Set.of("sourceAccountId", "destinationAccountNumber", "destinationIfsc",
                "amount", "remark", "verificationChallengeId"));
        return submit(actor, request, body, Method.ACCOUNT_IFSC, null, number(body, "destinationAccountNumber"),
                ifsc(body, "destinationIfsc"));
    }

    @PostMapping(path = TRANSFERS + "/own-account", consumes = JSON, produces = JSON)
    ResponseEntity<?> ownAccount(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                  InputStream input) {
        var body = payload(request, input, Set.of("sourceAccountId", "destinationAccountId", "amount", "remark",
                "verificationChallengeId"));
        return submit(actor, request, body, Method.OWN_ACCOUNT, uuid(text(body, "destinationAccountId")), null, null);
    }

    @PostMapping(path = TRANSFERS + "/challenges/{challengeId}/verify", consumes = JSON, produces = JSON)
    ResponseEntity<?> verifyOtp(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String challengeId,
                                HttpServletRequest request, InputStream input) {
        var body = payload(request, input, Set.of("code"));
        return response(HttpStatus.OK, transfers.verifyTransfer(actor, uuid(challengeId), text(body, "code"),
                AuthHttpActivation.requireDirectClientIp(environment, request)));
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

    private ResponseEntity<?> submit(AuthenticatedIdentity actor, HttpServletRequest request, JsonNode body,
                                     Method method, UUID destination, String number, String ifsc) {
        var amount = body.path("amount");
        if (!amount.isNumber()) {
            throw new ApexBankException("INVALID_TRANSFER_AMOUNT", HttpStatus.BAD_REQUEST, "A numeric amount is required.");
        }
        String proof = optionalText(body, "verificationChallengeId");
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        String key = keys.size() == 1 ? keys.getFirst() : null;
        var result = transfers.submit(actor, uuid(text(body, "sourceAccountId")), destination, number, ifsc, method,
                amount.decimalValue(), optionalText(body, "remark"), key, proof == null ? null : uuid(proof),
                AuthHttpActivation.requireDirectClientIp(environment, request));
        return switch (result) {
            case NeedsVerification pending -> response(HttpStatus.ACCEPTED, pending.challenge());
            case Finalized done -> {
                var receipt = done.receipt();
                yield response("SUCCESS".equals(receipt.status()) ? HttpStatus.CREATED : HttpStatus.CONFLICT,
                        new TransferResponse(receipt.transactionReference(), receipt.status(), receipt.transferMethod(), receipt.amount(),
                                receipt.feeAmount(), receipt.transactionAt(), receipt.remark(), receipt.failureReason(),
                                receipt.sourceAccountId(), method == Method.OWN_ACCOUNT ? receipt.destinationAccountId() : null,
                                receipt.destinationNumber(), receipt.destinationIfsc(), receipt.destinationHolder()));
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
                    enumeration(Method.class, params.getFirst("transferMethod")), enumeration(Kind.class, params.getFirst("transactionType")),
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

    private JsonNode payload(HttpServletRequest request, InputStream input, Set<String> allowed) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        try {
            var body = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).readTree(input);
            if (body != null && body.isObject() && allowed.containsAll(body.propertyNames())) {
                return body;
            }
        } catch (JacksonException invalidBody) {
            throw invalid();
        }
        throw invalid();
    }

    private static String text(JsonNode body, String field) {
        String value = optionalText(body, field);
        if (value == null) {
            throw invalid();
        }
        return value;
    }

    private static String optionalText(JsonNode body, String field) {
        var node = body.path(field);
        if (node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw invalid();
        }
        return node.stringValue();
    }

    private static UUID uuid(String value) {
        try {
            var id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            throw invalid();
        }
        throw invalid();
    }

    private static String number(JsonNode body, String field) {
        String value = text(body, field).strip();
        if (!value.matches("[0-9]{12}")) {
            throw invalid();
        }
        return value;
    }

    private static String ifsc(JsonNode body, String field) {
        String value = text(body, field).strip().toUpperCase(Locale.ROOT);
        if (!value.matches("[A-Z]{4}0[A-Z0-9]{6}")) {
            throw invalid();
        }
        return value;
    }

    private static <T> ResponseEntity<T> response(HttpStatus status, T body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid transfer request.");
    }

    record Verification(String transferMethod, boolean verified, Recipient recipient) {}
    @JsonInclude(JsonInclude.Include.NON_NULL)
    record TransferResponse(String transactionReference, String status, Method transferMethod, BigDecimal amount,
                            BigDecimal fees, Instant transactionAt, String remark, String failureReason,
                            UUID sourceAccountId, UUID destinationAccountId, String destinationAccountNumber,
                            String destinationIfsc, String accountHolderName) {}
}
