package com.apexbank.modules.loan.api;

import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.loan.application.LoanServicing;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.Set;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.loan.api.LoanHttpRequest.*;

@RestController
@RequestMapping(path = "/api/v1/loans/{loanId}", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LoanApplicationsController.ProofEnabled.class)
@RequiredArgsConstructor
class LoanServicingController {
    private static final String MANDATE = "/emi-payment-account";
    private static final String MANDATE_CHALLENGES = MANDATE + "/challenges";
    private final LoanServicing servicing;
    private final JsonMapper json;
    private final Environment environment;

    @PutMapping(path = MANDATE, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoanServicing.Mandate> replaceMandate(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("accountId", "verificationChallengeId"));
        var result = servicing.replaceMandate(actor, uuid(loanId), uuid(text(body, "accountId")), key(request),
                optionalUuid(body, "verificationChallengeId"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = MANDATE_CHALLENGES, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> startMandate(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("accountId"));
        var proof = servicing.startMandate(actor, uuid(loanId), uuid(text(body, "accountId")), key(request),
                AuthHttpActivation.requireDirectClientIp(environment, request));
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(proof);
    }

    @PostMapping(path = MANDATE_CHALLENGES + "/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> verifyMandate(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, @PathVariable String challengeId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("accountId", "code"));
        var proof = servicing.verifyMandate(actor, uuid(loanId), uuid(text(body, "accountId")), key(request), uuid(challengeId),
                text(body, "code"), AuthHttpActivation.requireDirectClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(proof);
    }
}
