package com.apexbank.modules.card.api;

import com.apexbank.modules.card.application.CreditCardBilling;
import com.apexbank.modules.card.application.CreditCardCreditSettlement;
import com.apexbank.modules.card.application.CreditCardPaymentAccounts;
import com.apexbank.modules.card.application.CreditCardPayments;
import com.apexbank.modules.card.application.CreditCardRewards;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.card.api.DebitCardRequest.*;

@RestController
@RequestMapping(path = "/api/v1/credit-cards/{cardId}", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(DebitCardsController.HttpEnabled.class)
@RequiredArgsConstructor
class CreditCardBillingController {
    private static final Set<String> FILTERS = Set.of("from", "to", "page", "pageSize");
    private static final Set<String> PAYMENT_FILTERS = Set.of("from", "to", "page", "pageSize", "status", "method", "sourceAccountId");
    private final CreditCardBilling billing;
    private final CreditCardCreditSettlement settlement;
    private final CreditCardPayments payments;
    private final CreditCardPaymentAccounts paymentAccounts;
    private final CreditCardRewards rewards;
    private final Environment environment;
    private final JsonMapper json;

    @GetMapping("/billing-cycles")
    ResponseEntity<CreditCardBilling.Page> cycles(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                   @PathVariable String cardId, @RequestParam MultiValueMap<String, String> params) {
        var filter = filter(params);
        return ok(billing.list(actor, uuid(cardId), filter.from(), filter.to(), filter.page(), filter.size()));
    }

    @GetMapping("/billing-cycles/{cycleId}")
    ResponseEntity<CreditCardBilling.Statement> cycle(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                       @PathVariable String cardId, @PathVariable String cycleId) {
        return ok(billing.get(actor, uuid(cardId), uuid(cycleId)));
    }

    @GetMapping("/payments")
    ResponseEntity<CreditCardPayments.Page> payments(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                      @PathVariable String cardId, @RequestParam MultiValueMap<String, String> params) {
        var filter = filter(params, PAYMENT_FILTERS);
        var state = params.getFirst("status");
        var method = params.getFirst("method");
        var source = params.getFirst("sourceAccountId");
        return ok(payments.history(actor, uuid(cardId), new CreditCardPayments.HistoryFilter(filter.from(), filter.to(),
                filter.page(), filter.size(), state == null ? null : enumValue(CreditCardPayments.PaymentStatus.class, state),
                method == null ? null : enumValue(CreditCardPayments.PaymentMethod.class, method), source == null ? null : uuid(source))));
    }

    @PostMapping(path = "/payments", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> pay(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                          HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("sourceAccountId", "amount", "remark", "verificationChallengeId"), false);
        Money payment;
        try {
            payment = Money.positive(amount(body, "amount"));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        String remark = optionalText(body, "remark");
        if (remark != null && (remark.length() > 500 || remark.codePoints().anyMatch(Character::isISOControl))) {
            throw invalid();
        }
        return switch (payments.pay(actor, uuid(cardId), uuid(text(body, "sourceAccountId")), payment, remark, key(request),
                optionalUuid(body, "verificationChallengeId"), AuthHttpActivation.requireTrustedClientIp(environment, request))) {
            case CreditCardPayments.Completed completed -> ok(completed.receipt());
            case CreditCardPayments.Pending pending -> ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending.verification());
        };
    }

    @GetMapping("/automatic-payment-account")
    ResponseEntity<CreditCardPaymentAccounts.Selection> automaticAccount(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                                         @PathVariable String cardId) {
        return ok(paymentAccounts.get(actor, uuid(cardId)));
    }

    @PutMapping(path = "/automatic-payment-account", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> setAutomaticAccount(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                          HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("accountId", "verificationChallengeId"), false);
        if (body.path("accountId").isMissingNode()) {
            throw invalid();
        }
        return switch (paymentAccounts.set(actor, uuid(cardId), optionalUuid(body, "accountId"),
                optionalUuid(body, "verificationChallengeId"), AuthHttpActivation.requireTrustedClientIp(environment, request))) {
            case CreditCardPaymentAccounts.Selected selected -> ok(selected.selection());
            case CreditCardPaymentAccounts.Pending pending -> ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending.verification());
        };
    }

    @GetMapping("/rewards")
    ResponseEntity<CreditCardRewards.Balance> rewardBalance(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                            @PathVariable String cardId) {
        return ok(rewards.get(actor, uuid(cardId)));
    }

    @GetMapping("/rewards/history")
    ResponseEntity<CreditCardRewards.Page> rewardHistory(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                          @PathVariable String cardId, @RequestParam MultiValueMap<String, String> params) {
        var filter = filter(params);
        return ok(rewards.history(actor, uuid(cardId), filter.from(), filter.to(), filter.page(), filter.size()));
    }

    @PostMapping(path = "/rewards/redemptions", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<CreditCardRewards.Receipt> redeem(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                                     HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("points"), false);
        if (!body.path("points").isIntegralNumber()) {
            throw invalid();
        }
        long points;
        try {
            points = body.path("points").bigIntegerValue().longValueExact();
        } catch (ArithmeticException malformed) {
            throw invalid();
        }
        return ok(rewards.redeem(actor, uuid(cardId), points, key(request)));
    }

    @PostMapping("/closure")
    ResponseEntity<CreditCardPaymentAccounts.Closed> close(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                            @PathVariable String cardId, HttpServletRequest request) {
        com.apexbank.shared.security.AuthBrowserOrigin.requireSameOrigin(request);
        return ok(paymentAccounts.close(actor, uuid(cardId)));
    }

    @PostMapping(path = "/credit-balance-settlements", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> settle(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                             HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("destinationAccountId", "amount", "verificationChallengeId"), false);
        Money requested;
        try {
            requested = Money.positive(amount(body, "amount"));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        return switch (settlement.settle(actor, uuid(cardId), uuid(text(body, "destinationAccountId")), requested, key(request),
                optionalUuid(body, "verificationChallengeId"), AuthHttpActivation.requireTrustedClientIp(environment, request))) {
            case CreditCardCreditSettlement.Completed completed -> ok(completed.receipt());
            case CreditCardCreditSettlement.Pending pending -> ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending.verification());
        };
    }

    private static Filter filter(MultiValueMap<String, String> params) {
        return filter(params, FILTERS);
    }

    private static Filter filter(MultiValueMap<String, String> params, Set<String> fields) {
        if (!fields.containsAll(params.keySet()) || params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        try {
            return new Filter(date(params.getFirst("from")), date(params.getFirst("to")),
                    integer(params.getFirst("page"), 0), integer(params.getFirst("pageSize"), 20));
        } catch (IllegalArgumentException | DateTimeException malformed) {
            throw invalid();
        }
    }

    private static <T> ResponseEntity<T> ok(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    private record Filter(LocalDate from, LocalDate to, int page, int size) {}
}
