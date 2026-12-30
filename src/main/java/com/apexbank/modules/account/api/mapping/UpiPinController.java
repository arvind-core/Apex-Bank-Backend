package com.apexbank.modules.account.api.mapping;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.query.UpiPinStatus;
import org.springframework.web.bind.annotation.GetMapping;
import com.apexbank.modules.auth.application.otp.CustomerAccountOtp.Challenge;
import com.apexbank.modules.auth.application.otp.UpiPinOperations;
import com.apexbank.modules.auth.application.otp.UpiPinOperations.Operation;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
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
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

import static com.apexbank.modules.account.api.AccountPaymentRequest.optionalText;
import static com.apexbank.modules.account.api.AccountPaymentRequest.payload;
import static com.apexbank.modules.account.api.AccountPaymentRequest.text;
import static com.apexbank.modules.account.api.AccountPaymentRequest.uuid;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
@ConditionalOnProperty(name = "apexbank.auth.otp.enabled", havingValue = "true")
class UpiPinController {
    private static final String PATH = "/api/v1/upis/pin";
    private static final String JSON = MediaType.APPLICATION_JSON_VALUE;

    private final UpiPinOperations pins;
    private final UpiPinStatus status;
    private final JsonMapper json;
    private final Environment environment;

    record Status(boolean configured) {}

    @GetMapping(path = PATH + "/status", produces = JSON)
    ResponseEntity<Status> status(@AuthenticationPrincipal AuthenticatedIdentity actor) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .body(new Status(status.configured(actor)));
    }

    @PostMapping(path = PATH + "/setup", consumes = JSON, produces = JSON)
    ResponseEntity<Challenge> setup(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                    InputStream body) {
        return submit(actor, Operation.SETUP, request, body);
    }

    @PostMapping(path = PATH + "/change", consumes = JSON, produces = JSON)
    ResponseEntity<Challenge> change(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                     InputStream body) {
        return submit(actor, Operation.CHANGE, request, body);
    }

    @PostMapping(path = PATH + "/reset", consumes = JSON, produces = JSON)
    ResponseEntity<Challenge> reset(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                    InputStream body) {
        return submit(actor, Operation.RESET, request, body);
    }

    @PostMapping(path = PATH + "/challenges/{challengeId}/verify", consumes = JSON, produces = JSON)
    ResponseEntity<Challenge> verify(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String challengeId,
                                     HttpServletRequest request, InputStream body) {
        var input = payload(json, request, body, Set.of("code"));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(pins.verifyChallenge(actor, uuid(challengeId),
                text(input, "code"), AuthHttpActivation.requireTrustedClientIp(environment, request)));
    }

    private ResponseEntity<Challenge> submit(AuthenticatedIdentity actor, Operation operation, HttpServletRequest request,
                                             InputStream body) {
        boolean change = operation == Operation.CHANGE;
        var fields = change ? Set.of("currentPin", "newPin", "verificationChallengeId")
                : Set.of("newPin", "verificationChallengeId");
        var input = payload(json, request, body, fields);
        String challenge = optionalText(input, "verificationChallengeId");
        return pins.submit(actor, operation, change ? text(input, "currentPin") : null, text(input, "newPin"),
                        challenge == null ? null : uuid(challenge), AuthHttpActivation.requireTrustedClientIp(environment, request))
                .map(issued -> ResponseEntity.accepted().cacheControl(CacheControl.noStore()).body(issued))
                .orElseGet(() -> ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build());
    }
}
