package com.apexbank.modules.card.api;

import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.card.application.CreditCardPurchases;
import com.apexbank.modules.card.application.CreditCards;
import com.apexbank.modules.card.application.CreditCards.Action;
import com.apexbank.modules.card.application.CreditCards.Change;
import com.apexbank.modules.finance.application.history.CreditCardPurchaseHistory;
import com.apexbank.modules.finance.application.history.TransactionHistory;
import com.apexbank.shared.money.Money;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.time.DateTimeException;
import java.util.List;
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
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.card.api.DebitCardRequest.*;

@RestController
@RequestMapping(path = "/api/v1/credit-cards", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(DebitCardsController.HttpEnabled.class)
@RequiredArgsConstructor
class CreditCardsController {
    private static final String PROOF = "verificationChallengeId";
    private static final Set<String> HISTORY_FILTERS = Set.of("from", "to", "merchantCategory", "status", "page", "pageSize");
    private final CreditCards cards;
    private final CreditCardPurchases purchases;
    private final Environment environment;
    private final JsonMapper json;

    @GetMapping
    ResponseEntity<List<CreditCards.View>> list(@AuthenticationPrincipal AuthenticatedIdentity actor) {
        return ok(cards.list(actor));
    }

    @GetMapping("/{cardId}")
    ResponseEntity<CreditCards.View> get(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId) {
        return ok(cards.get(actor, uuid(cardId)));
    }

    @PostMapping("/{cardId}/{operation:activate|block|unblock}")
    ResponseEntity<?> status(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                             @PathVariable String operation, HttpServletRequest request, InputStream input) throws IOException {
        var action = switch (operation) {
            case "activate" -> Action.ACTIVATE;
            case "block" -> Action.BLOCK;
            case "unblock" -> Action.UNBLOCK;
            default -> throw invalid();
        };
        var body = read(json, request, input, Set.of(PROOF), true);
        return response(cards.change(actor, uuid(cardId), new Change(action, null, null, null, null),
                optionalUuid(body, PROOF), ip(request)));
    }

    @PutMapping(path = "/{cardId}/pin", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> pin(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                          HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("currentPin", "newPin", PROOF), false);
        var current = optionalText(body, "currentPin");
        var change = new Change(current == null ? Action.SET_PIN : Action.CHANGE_PIN, current, text(body, "newPin"), null, null);
        return response(cards.change(actor, uuid(cardId), change, optionalUuid(body, PROOF), ip(request)));
    }

    @PatchMapping(path = "/{cardId}/controls", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> controls(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                               HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("onlineEnabled", "internationalEnabled", PROOF), false);
        var online = optionalBoolean(body, "onlineEnabled");
        var international = optionalBoolean(body, "internationalEnabled");
        if (online == null && international == null) {
            throw invalid();
        }
        return response(cards.change(actor, uuid(cardId), new Change(Action.CONTROLS, null, null, online, international),
                optionalUuid(body, PROOF), ip(request)));
    }

    @PostMapping(path = "/{cardId}/challenges/{action}/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> verify(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                     @PathVariable String action, @PathVariable String challengeId,
                                     HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("code"), false);
        return ok(cards.verify(actor, uuid(cardId), enumValue(Action.class, action), uuid(challengeId), text(body, "code"), ip(request)));
    }

    @PostMapping(path = "/{cardId}/purchases", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> purchase(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                               HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("amount", "merchantName", "merchantCategory", "isInternational",
                "onlinePurchase", "pin", PROOF), false);
        Money amount;
        try {
            amount = Money.positive(amount(body, "amount"));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        var international = optionalBoolean(body, "isInternational");
        var online = optionalBoolean(body, "onlinePurchase");
        if (international == null || online == null) {
            throw invalid();
        }
        var purchase = new CreditCardPurchases.Purchase(amount, text(body, "merchantName"), text(body, "merchantCategory"),
                international, online);
        var result = purchases.purchase(actor, uuid(cardId), purchase, text(body, "pin"),
                optionalUuid(body, PROOF), key(request), ip(request));
        return switch (result) {
            case CreditCardPurchases.Completed completed -> ok(completed.purchase());
            case CreditCardPurchases.Pending pending -> accepted(pending.verification());
        };
    }

    @GetMapping("/{cardId}/transactions")
    ResponseEntity<CreditCardPurchaseHistory.Page> transactions(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                                @PathVariable String cardId,
                                                                @RequestParam MultiValueMap<String, String> params) {
        if (!HISTORY_FILTERS.containsAll(params.keySet()) || params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        CreditCardPurchaseHistory.Query query;
        try {
            var status = params.getFirst("status");
            query = new CreditCardPurchaseHistory.Query(date(params.getFirst("from")), date(params.getFirst("to")),
                    params.getFirst("merchantCategory"), status == null ? null : enumValue(TransactionHistory.State.class, status),
                    integer(params.getFirst("page"), 0), integer(params.getFirst("pageSize"), 20));
        } catch (IllegalArgumentException | DateTimeException malformed) {
            throw invalid();
        }
        return ok(purchases.transactions(actor, uuid(cardId), query));
    }

    private String ip(HttpServletRequest request) {
        return AuthHttpActivation.requireTrustedClientIp(environment, request);
    }

    private static ResponseEntity<?> response(CreditCards.Result result) {
        return switch (result) {
            case CreditCards.Completed completed -> ok(completed.card());
            case CreditCards.Pending pending -> accepted(pending.verification());
        };
    }

    private static <T> ResponseEntity<T> ok(T value) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
    }

    private static ResponseEntity<Challenge> accepted(Challenge challenge) {
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(challenge);
    }
}
