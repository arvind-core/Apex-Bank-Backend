package com.apexbank.modules.card.api;

import com.apexbank.modules.card.application.DebitCardView;
import com.apexbank.modules.card.application.DebitCards;
import com.apexbank.modules.card.application.DebitCardPins;
import com.apexbank.modules.card.application.DebitCardLimits;
import com.apexbank.modules.card.application.DebitCardReplacement;
import com.apexbank.modules.card.application.DebitCardPurchases;
import com.apexbank.modules.card.application.DebitCardServicing;
import com.apexbank.modules.card.application.DebitCardServicing.BlockReason;
import com.apexbank.modules.card.application.DebitCardServicing.Operation;
import com.apexbank.modules.card.domain.Limits;
import com.apexbank.modules.finance.application.history.DebitCardPurchaseHistory;
import com.apexbank.modules.finance.application.history.TransactionHistory;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.DateTimeException;
import java.util.List;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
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

import static com.apexbank.modules.card.api.DebitCardRequest.optionalText;
import static com.apexbank.modules.card.api.DebitCardRequest.optionalBoolean;
import static com.apexbank.modules.card.api.DebitCardRequest.optionalUuid;
import static com.apexbank.modules.card.api.DebitCardRequest.read;
import static com.apexbank.modules.card.api.DebitCardRequest.text;
import static com.apexbank.modules.card.api.DebitCardRequest.uuid;

@RestController
@RequestMapping(path = DebitCardsController.PATH, produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(DebitCardsController.HttpEnabled.class)
@RequiredArgsConstructor
class DebitCardsController {
    static final String PATH = "/api/v1/debit-cards";
    private static final Set<String> HISTORY_FILTERS = Set.of("page", "pageSize", "from", "to", "direction", "status");

    private final DebitCards cards;
    private final DebitCardPins pins;
    private final DebitCardServicing servicing;
    private final DebitCardLimits limits;
    private final DebitCardReplacement replacements;
    private final DebitCardPurchases purchases;
    private final Environment environment;
    private final JsonMapper json;

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<DebitCardView> issue(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                       HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("accountId"), false);
        var card = cards.issue(actor, uuid(text(body, "accountId")), DebitCardRequest.key(request));
        return ResponseEntity.created(URI.create(PATH + "/" + card.cardId()))
                .cacheControl(CacheControl.noStore()).body(card);
    }

    @GetMapping
    ResponseEntity<List<DebitCardView>> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                          HttpServletRequest request) {
        requireNoQuery(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cards.list(actor));
    }

    @GetMapping("/{cardId}")
    ResponseEntity<DebitCardView> get(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                     @PathVariable String cardId, HttpServletRequest request) {
        requireNoQuery(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cards.get(actor, uuid(cardId)));
    }

    @GetMapping("/{cardId}/transactions")
    ResponseEntity<DebitCardPurchaseHistory.Page> transactions(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                               @PathVariable String cardId,
                                                               @RequestParam MultiValueMap<String, String> params) {
        if (!HISTORY_FILTERS.containsAll(params.keySet()) || params.values().stream().anyMatch(values -> values.size() != 1)) {
            throw DebitCardRequest.invalid();
        }
        DebitCardPurchaseHistory.Query query;
        try {
            String direction = params.getFirst("direction");
            String status = params.getFirst("status");
            query = new DebitCardPurchaseHistory.Query(DebitCardRequest.date(params.getFirst("from")),
                    DebitCardRequest.date(params.getFirst("to")),
                    direction == null ? null : DebitCardRequest.enumValue(TransactionHistory.Direction.class, direction),
                    status == null ? null : DebitCardRequest.enumValue(TransactionHistory.State.class, status),
                    DebitCardRequest.integer(params.getFirst("page"), 0), DebitCardRequest.integer(params.getFirst("pageSize"), 20));
        } catch (IllegalArgumentException | DateTimeException invalid) {
            throw DebitCardRequest.invalid();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(cards.transactions(actor, uuid(cardId), query));
    }

    @PostMapping("/{cardId}/activate")
    ResponseEntity<?> activate(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("verificationChallengeId"), true);
        var activation = cards.activate(actor, uuid(cardId), optionalUuid(body, "verificationChallengeId"),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return switch (activation) {
            case DebitCards.Activated completed -> ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(completed.card());
            case DebitCards.PendingActivation pending -> ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                    .body(pending.challenge());
        };
    }

    @PostMapping(path = "/{cardId}/activation-challenges/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> verifyActivation(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                       @PathVariable String challengeId, HttpServletRequest request,
                                       InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("code"), false);
        var verified = cards.verifyActivation(actor, uuid(cardId), uuid(challengeId), text(body, "code"),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(verified);
    }

    @PutMapping(path = "/{cardId}/pin", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> pin(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                          HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("currentPin", "newPin", "verificationChallengeId"), false);
        var pending = pins.submit(actor, uuid(cardId), optionalText(body, "currentPin"), text(body, "newPin"),
                optionalUuid(body, "verificationChallengeId"), AuthHttpActivation.requireTrustedClientIp(environment, request));
        if (pending.isPresent()) {
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending.get());
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).build();
    }

    @PostMapping(path = "/{cardId}/pin-challenges/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> verifyPin(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                @PathVariable String challengeId, HttpServletRequest request,
                                InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("code"), false);
        var verified = pins.verify(actor, uuid(cardId), uuid(challengeId), text(body, "code"),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(verified);
    }

    @PostMapping(path = "/{cardId}/block", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> block(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                            HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("reason", "verificationChallengeId"), false);
        BlockReason reason = DebitCardRequest.enumValue(BlockReason.class, text(body, "reason"));
        return servicingResponse(servicing.block(actor, uuid(cardId), reason, optionalUuid(body, "verificationChallengeId"),
                AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @PostMapping("/{cardId}/unblock")
    ResponseEntity<?> unblock(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                              HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("verificationChallengeId"), true);
        return servicingResponse(servicing.unblock(actor, uuid(cardId), optionalUuid(body, "verificationChallengeId"),
                AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @PatchMapping(path = "/{cardId}/controls", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> updateControls(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                     HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("onlineEnabled", "internationalEnabled", "verificationChallengeId"), false);
        return servicingResponse(servicing.updateControls(actor, uuid(cardId), optionalBoolean(body, "onlineEnabled"),
                optionalBoolean(body, "internationalEnabled"), optionalUuid(body, "verificationChallengeId"),
                AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    @PostMapping(path = "/{cardId}/servicing-challenges/{operation}/{challengeId}/verify",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> verifyServicing(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                      @PathVariable String operation, @PathVariable String challengeId,
                                      HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("code"), false);
        String ip = AuthHttpActivation.requireTrustedClientIp(environment, request);
        if ("limit-change".equals(operation)) {
            var verified = limits.verify(actor, uuid(cardId), uuid(challengeId), text(body, "code"), ip);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(verified);
        }
        if ("replacement".equals(operation)) {
            var verified = replacements.verify(actor, uuid(cardId), uuid(challengeId), text(body, "code"), ip);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(verified);
        }
        if ("purchase".equals(operation)) {
            var verified = purchases.verify(actor, uuid(cardId), uuid(challengeId), text(body, "code"), ip);
            return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(verified);
        }
        Operation action = switch (operation) {
            case "block" -> Operation.BLOCK;
            case "unblock" -> Operation.UNBLOCK;
            case "controls" -> Operation.CONTROLS;
            default -> throw DebitCardRequest.invalid();
        };
        var verified = servicing.verify(actor, uuid(cardId), action, uuid(challengeId), text(body, "code"), ip);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(verified);
    }

    @PostMapping(path = "/{cardId}/purchases", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> purchase(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                               HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("amount", "merchantName", "merchantCategory", "isInternational",
                "onlinePurchase", "pin", "verificationChallengeId"), false);
        Boolean international = optionalBoolean(body, "isInternational");
        Boolean online = optionalBoolean(body, "onlinePurchase");
        if (international == null || online == null) {
            throw DebitCardRequest.invalid();
        }
        var purchase = DebitCardPurchases.Purchase.from(DebitCardRequest.amount(body, "amount"),
                text(body, "merchantName"), text(body, "merchantCategory"), international, online);
        return switch (purchases.purchase(actor, uuid(cardId), purchase, text(body, "pin"),
                optionalUuid(body, "verificationChallengeId"), DebitCardRequest.key(request),
                AuthHttpActivation.requireTrustedClientIp(environment, request))) {
            case DebitCardPurchases.VerificationRequired pending ->
                    ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending.challenge());
            case DebitCardPurchases.Completed completed ->
                    ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(completed.receipt());
        };
    }

    @PostMapping("/{cardId}/replacement")
    ResponseEntity<?> replace(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                              HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("verificationChallengeId"), true);
        return switch (replacements.submit(actor, uuid(cardId), optionalUuid(body, "verificationChallengeId"),
                DebitCardRequest.key(request), AuthHttpActivation.requireTrustedClientIp(environment, request))) {
            case DebitCardReplacement.VerificationRequired pending ->
                    ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending.challenge());
            case DebitCardReplacement.Replaced completed -> ResponseEntity
                    .created(URI.create(PATH + "/" + completed.card().cardId()))
                    .cacheControl(CacheControl.noStore()).body(completed.card());
        };
    }

    @PostMapping(path = "/{cardId}/limit-requests", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<?> changeLimit(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String cardId,
                                  HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("limitType", "requestedLimit", "verificationChallengeId"), false);
        return switch (limits.submit(actor, uuid(cardId), DebitCardRequest.enumValue(Limits.Type.class, text(body, "limitType")),
                DebitCardRequest.amount(body, "requestedLimit"), optionalUuid(body, "verificationChallengeId"),
                DebitCardRequest.key(request), AuthHttpActivation.requireTrustedClientIp(environment, request))) {
            case DebitCardLimits.VerificationRequired pending ->
                    ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending.challenge());
            case DebitCardLimits.Submitted result -> ResponseEntity.status(result.request() == null
                            ? HttpStatus.OK : HttpStatus.CREATED).cacheControl(CacheControl.noStore()).body(result);
        };
    }

    private static ResponseEntity<?> servicingResponse(DebitCardServicing.Result result) {
        return switch (result) {
            case DebitCardServicing.Applied completed ->
                    ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(completed.card());
            case DebitCardServicing.VerificationRequired pending ->
                    ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(pending.challenge());
        };
    }

    private static void requireNoQuery(HttpServletRequest request) {
        if (request.getQueryString() != null) {
            throw DebitCardRequest.invalid();
        }
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerAccounts(context.getEnvironment());
        }
    }
}
