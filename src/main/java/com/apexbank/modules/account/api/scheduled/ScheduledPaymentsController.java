package com.apexbank.modules.account.api.scheduled;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.scheduled.ScheduledPayments;
import com.apexbank.modules.account.application.scheduled.ScheduledPayments.Created;
import com.apexbank.modules.account.application.scheduled.ScheduledPayments.NeedsVerification;
import com.apexbank.modules.account.domain.ScheduledPayment.Status;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentViews.Page;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentViews.View;
import com.apexbank.modules.upi.application.UpiRecipients;
import com.apexbank.modules.upi.application.UpiRecipients.Kind;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import com.apexbank.modules.account.application.scheduled.ScheduledPaymentSyncWorker;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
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
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.beans.factory.ObjectProvider;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.account.api.AccountPaymentRequest.invalid;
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
class ScheduledPaymentsController {
    private static final String PATH = "/api/v1/scheduled-payments";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;
    private static final Set<String> FILTERS = Set.of("status", "sourceAccountId", "fromDate", "toDate", "page", "pageSize");

    private final ScheduledPayments payments;
    private final UpiRecipients upis;
    private final Environment environment;
    private final JsonMapper json;
    private final ObjectProvider<ScheduledPaymentSyncWorker> synchronization;

    @PostMapping(path = PATH, consumes = JSON, produces = JSON)
    ResponseEntity<?> create(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                             InputStream input) {
        return create(actor, request, input, false);
    }

    @PostMapping(path = PATH + "/quote", consumes = JSON, produces = JSON)
    ResponseEntity<?> quote(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request, InputStream input) {
        return create(actor, request, input, true);
    }

    private ResponseEntity<?> create(AuthenticatedIdentity actor, HttpServletRequest request, InputStream input, boolean quote) {
        var body = paymentPayload(json, request, input, Set.of("sourceAccountId", "sourceUpiId", "recipient", "amount",
                "scheduledAt", "remark"), quote, true);
        var recipient = body.path("recipient");
        if (!recipient.isObject() || !Set.of("type", "value").equals(recipient.propertyNames())) {
            throw invalid();
        }
        Kind kind = switch (text(recipient, "type")) {
            case "UPI_ID" -> Kind.UPI;
            case "PHONE_NUMBER" -> Kind.PHONE;
            default -> throw invalid();
        };
        var address = upis.address(text(recipient, "value"), kind);
        var amount = body.path("amount");
        if (!amount.isNumber()) {
            throw invalid();
        }
        Instant at;
        try {
            at = OffsetDateTime.parse(text(body, "scheduledAt")).toInstant();
        } catch (DateTimeParseException invalidDate) {
            throw invalid();
        }
        if (quote) {
            return response(HttpStatus.OK, payments.quote(actor, uuid(text(body, "sourceAccountId")), text(body, "sourceUpiId"),
                    address, amount.decimalValue(), at, optionalText(body, "remark")));
        }
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        var proof = optionalText(body, "verificationChallengeId");
        var result = payments.create(actor, uuid(text(body, "sourceAccountId")), text(body, "sourceUpiId"), address,
                amount.decimalValue(), at, optionalText(body, "remark"), text(body, "upiPin"),
                keys.size() == 1 ? keys.getFirst() : null, proof == null ? null : uuid(proof),
                AuthHttpActivation.requireTrustedClientIp(environment, request), quoteId(body));
        return switch (result) {
            case Created created -> {
                if (!created.replayed()) {
                    synchronize(created.payment().id());
                }
                yield response(HttpStatus.CREATED, created.payment());
            }
            case NeedsVerification pending -> response(HttpStatus.ACCEPTED, pending.challenge());
        };
    }

    @PostMapping(path = PATH + "/challenges/{challengeId}/verify", consumes = JSON, produces = JSON)
    ResponseEntity<?> verify(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String challengeId,
                             HttpServletRequest request, InputStream input) {
        var body = payload(json, request, input, Set.of("code"));
        return response(HttpStatus.OK, payments.verify(actor, uuid(challengeId), text(body, "code"),
                AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @GetMapping(path = PATH, produces = JSON)
    ResponseEntity<Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                              @RequestParam MultiValueMap<String, String> filters) {
        if (!FILTERS.containsAll(filters.keySet()) || filters.values().stream().anyMatch(v -> v.size() != 1)) {
            throw invalid();
        }
        String status = filters.getFirst("status");
        String source = filters.getFirst("sourceAccountId");
        try {
            return response(HttpStatus.OK, payments.list(actor, status == null ? null : Status.valueOf(status),
                    source == null ? null : uuid(source), date(filters.getFirst("fromDate")), date(filters.getFirst("toDate")),
                    integer(filters.getFirst("page"), 0), integer(filters.getFirst("pageSize"), 20)));
        } catch (IllegalArgumentException | DateTimeParseException invalidFilter) {
            throw invalid();
        }
    }

    @GetMapping(path = PATH + "/{id}", produces = JSON)
    ResponseEntity<View> get(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String id,
                             @RequestParam MultiValueMap<String, String> filters) {
        if (!filters.isEmpty()) {
            throw invalid();
        }
        return response(HttpStatus.OK, payments.get(actor, uuid(id)));
    }

    @DeleteMapping(PATH + "/{id}")
    ResponseEntity<Void> cancel(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String id,
                                HttpServletRequest request) throws IOException {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null || request.getInputStream().read() != -1) {
            throw invalid();
        }
        UUID paymentId = uuid(id);
        payments.cancel(actor, paymentId);
        synchronize(paymentId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private static LocalDate date(String value) {
        if (value == null) {
            return null;
        }
        if (!value.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || value.startsWith("0000")) {
            throw invalid();
        }
        return LocalDate.parse(value);
    }

    private static int integer(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (!value.matches("[0-9]{1,10}")) {
            throw invalid();
        }
        return Integer.parseInt(value);
    }

    private static <T> ResponseEntity<T> response(HttpStatus status, T body) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore()).body(body);
    }

    private void synchronize(UUID paymentId) {
        synchronization.ifAvailable(
                worker -> worker.synchronizeAfterCommit(paymentId)
        );
    }
}
