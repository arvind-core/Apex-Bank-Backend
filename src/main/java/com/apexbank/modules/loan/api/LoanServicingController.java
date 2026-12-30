package com.apexbank.modules.loan.api;

import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.loan.application.LoanServicing;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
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
import tools.jackson.databind.JsonNode;

import static com.apexbank.modules.loan.api.LoanHttpRequest.*;

@RestController
@RequestMapping(path = "/api/v1/loans/{loanId}", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(LoanApplicationsController.ProofEnabled.class)
@RequiredArgsConstructor
class LoanServicingController {
    private static final String MANDATE = "/emi-payment-account";
    private static final String MANDATE_CHALLENGES = MANDATE + "/challenges";
    private static final String PAYMENT = "/emi-payments";
    private static final String PAYMENT_CHALLENGES = PAYMENT + "/challenges";
    private static final String CLOSURE = "/early-closure";
    private static final String CLOSURE_CHALLENGES = CLOSURE + "/challenges";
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
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(proof);
    }

    @PostMapping(path = MANDATE_CHALLENGES + "/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> verifyMandate(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, @PathVariable String challengeId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("accountId", "code"));
        var proof = servicing.verifyMandate(actor, uuid(loanId), uuid(text(body, "accountId")), key(request), uuid(challengeId),
                text(body, "code"), AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(proof);
    }

    @PostMapping(path = PAYMENT, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoanServicing.Receipt> pay(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("sourceAccountId", "paymentMode", "numberOfEmis", "verificationChallengeId"));
        var result = servicing.pay(actor, uuid(loanId), payment(body), key(request), optionalUuid(body, "verificationChallengeId"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = PAYMENT_CHALLENGES, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> startPayment(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("sourceAccountId", "paymentMode", "numberOfEmis"));
        var proof = servicing.startPayment(actor, uuid(loanId), payment(body), key(request),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(proof);
    }

    @PostMapping(path = PAYMENT_CHALLENGES + "/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> verifyPayment(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, @PathVariable String challengeId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("sourceAccountId", "paymentMode", "numberOfEmis", "code"));
        var proof = servicing.verifyPayment(actor, uuid(loanId), payment(body), key(request), uuid(challengeId), text(body, "code"),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(proof);
    }

    private static LoanServicing.Payment payment(JsonNode body) {
        var mode = switch (text(body, "paymentMode")) {
            case "DUE" -> LoanServicing.Mode.DUE;
            case "ADVANCE" -> LoanServicing.Mode.ADVANCE;
            default -> throw invalid();
        };
        Integer count = body.has("numberOfEmis") ? integer(body, "numberOfEmis") : null;
        return new LoanServicing.Payment(uuid(text(body, "sourceAccountId")), mode, count);
    }

    @PostMapping(path = CLOSURE, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<LoanServicing.ClosureReceipt> close(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("sourceAccountId", "asOf", "servicingVersion", "verificationChallengeId"));
        var result = servicing.close(actor, uuid(loanId), closure(body), key(request), optionalUuid(body, "verificationChallengeId"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    @PostMapping(path = CLOSURE_CHALLENGES, consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> startClosure(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("sourceAccountId", "asOf", "servicingVersion"));
        var proof = servicing.startClosure(actor, uuid(loanId), closure(body), key(request),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(proof);
    }

    @PostMapping(path = CLOSURE_CHALLENGES + "/{challengeId}/verify", consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> verifyClosure(@AuthenticationPrincipal AuthenticatedIdentity actor,
            @PathVariable String loanId, @PathVariable String challengeId, HttpServletRequest request, InputStream input) {
        var body = read(json, request, input, Set.of("sourceAccountId", "asOf", "servicingVersion", "code"));
        var proof = servicing.verifyClosure(actor, uuid(loanId), closure(body), key(request), uuid(challengeId), text(body, "code"),
                AuthHttpActivation.requireTrustedClientIp(environment, request));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(proof);
    }

    private static LoanServicing.Closure closure(JsonNode body) {
        String asOf = text(body, "asOf");
        long version = longValue(body, "servicingVersion");
        if (!asOf.matches("[0-9]{4}-[0-9]{2}-[0-9]{2}") || asOf.startsWith("0000") || version < 0) {
            throw invalid();
        }
        try {
            return new LoanServicing.Closure(uuid(text(body, "sourceAccountId")), LocalDate.parse(asOf), version);
        } catch (DateTimeParseException malformed) {
            throw invalid();
        }
    }
}
