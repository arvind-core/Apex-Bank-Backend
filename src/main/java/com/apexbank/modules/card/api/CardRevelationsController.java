package com.apexbank.modules.card.api;

import com.apexbank.modules.card.application.CardRevelations;
import com.apexbank.modules.card.application.CardRevelations.Operation;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.card.api.DebitCardRequest.read;
import static com.apexbank.modules.card.api.DebitCardRequest.text;
import static com.apexbank.modules.card.api.DebitCardRequest.uuid;

@RestController
@RequestMapping(path = "/api/v1/{cards:debit-cards|credit-cards}/{cardId}/{field:number-reveal|cvv-reveal}",
        produces = MediaType.APPLICATION_JSON_VALUE, consumes = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(DebitCardsController.HttpEnabled.class)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
@RequiredArgsConstructor
class CardRevelationsController {
    private static final String PROOF = "verificationChallengeId";
    private final CardRevelations revelations;
    private final Environment environment;
    private final JsonMapper json;

    @PostMapping
    ResponseEntity<?> submit(@AuthenticationPrincipal AuthenticatedIdentity actor,
                             @PathVariable String cards, @PathVariable String cardId, @PathVariable String field,
                             HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("requestId", PROOF), false);
        var operation = operation(cards, field);
        var id = uuid(cardId);
        var attempt = uuid(text(body, "requestId"));
        String ip = AuthHttpActivation.requireTrustedClientIp(environment, request);
        if (body.has(PROOF)) {
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(revelations.disclose(actor, id, operation, attempt, uuid(text(body, PROOF))));
        }
        var challenge = revelations.start(actor, id, operation, attempt, ip);
        return ("VERIFIED".equals(challenge.status()) ? ResponseEntity.ok() : ResponseEntity.accepted())
                .cacheControl(CacheControl.noStore()).body(challenge);
    }

    @PostMapping("/challenges/{challengeId}/verify")
    ResponseEntity<?> verify(@AuthenticationPrincipal AuthenticatedIdentity actor,
                             @PathVariable String cards, @PathVariable String cardId, @PathVariable String field,
                             @PathVariable String challengeId, HttpServletRequest request, InputStream input) throws IOException {
        var body = read(json, request, input, Set.of("code"), false);
        var verified = revelations.verify(actor, uuid(cardId), operation(cards, field), uuid(challengeId),
                text(body, "code"), AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(verified);
    }

    private static Operation operation(String cards, String field) {
        boolean cvv = "cvv-reveal".equals(field);
        return "credit-cards".equals(cards) ? (cvv ? Operation.CREDIT_CVV : Operation.CREDIT_NUMBER)
                : (cvv ? Operation.DEBIT_CVV : Operation.DEBIT_NUMBER);
    }
}
