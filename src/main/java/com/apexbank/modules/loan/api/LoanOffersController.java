package com.apexbank.modules.loan.api;

import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.loan.application.LoanOffers;
import com.apexbank.modules.loan.application.LoanOffers.OfferResponse;
import com.apexbank.modules.loan.application.LoanOffers.Response;
import com.apexbank.modules.loan.domain.LoanApplicationDetails;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Set;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.loan.api.LoanHttpRequest.*;

@RestController
@RequestMapping(path = LoanOffersController.PATH, produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LoanProductsController.CustomerEnabled.class)
@RequiredArgsConstructor
class LoanOffersController {
    static final String PATH = "/api/v1/loan-applications/{applicationId}/offer-acceptance";
    private final LoanOffers offers;
    private final JsonMapper json;

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoanApplicationDetails> respond(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                    @PathVariable String applicationId,
                                                    HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("decision", "offerId", "accountId", "automaticEmiConsent",
                "verificationChallengeId"));
        Response decision;
        try {
            decision = Response.valueOf(text(body, "decision"));
        } catch (IllegalArgumentException malformed) {
            throw invalid();
        }
        var proof = optionalUuid(body, "verificationChallengeId");
        if (decision == Response.DECLINE && proof != null) {
            throw invalid();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(offers.respond(actor, response(applicationId, body, decision), key(request), proof));
    }

    @RestController
    @RequestMapping(path = PATH + "/challenges", produces = MediaType.APPLICATION_JSON_VALUE)
    @ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
    @Conditional(LoanApplicationsController.ProofEnabled.class)
    @RequiredArgsConstructor
    static class Proof {
        private final LoanOffers offers;
        private final JsonMapper json;
        private final Environment environment;

        @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<Challenge> start(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String applicationId,
                                         HttpServletRequest request, InputStream input) {
            var body = read(json, request, input, Set.of("offerId", "accountId", "automaticEmiConsent"));
            return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                    .body(offers.startProof(actor, response(applicationId, body, Response.ACCEPT),
                            key(request), AuthHttpActivation.requireTrustedClientIp(environment, request)));
        }

        @PostMapping(path = "/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
        ResponseEntity<Challenge> verify(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String applicationId,
                                          @PathVariable String challengeId, HttpServletRequest request, InputStream input) {
            var body = read(json, request, input, Set.of("offerId", "accountId", "automaticEmiConsent", "code"));
            return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                    .body(offers.verifyProof(actor, response(applicationId, body, Response.ACCEPT), key(request), uuid(challengeId),
                            text(body, "code"), AuthHttpActivation.requireTrustedClientIp(environment, request)));
        }
    }

    private static OfferResponse response(String applicationId, JsonNode body, Response decision) {
        return new OfferResponse(uuid(applicationId), uuid(text(body, "offerId")), decision, optionalUuid(body, "accountId"),
                Boolean.TRUE.equals(optionalFlag(body, "automaticEmiConsent")));
    }

    private static UUID optionalUuid(JsonNode body, String field) {
        return body.has(field) ? uuid(text(body, field)) : null;
    }
}
