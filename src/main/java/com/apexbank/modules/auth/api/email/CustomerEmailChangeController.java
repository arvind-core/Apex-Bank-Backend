package com.apexbank.modules.auth.api.email;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.time.Instant;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/customers/me/email")
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(CustomerEmailChangeController.HttpEnabled.class)
@RequiredArgsConstructor
class CustomerEmailChangeController {
    private final OtpChallengeApplicationService emailChange;
    private final OtpClientIpResolver clientIp;
    private final JsonMapper json;

    @PostMapping(path = "/change", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Challenge> start(@AuthenticationPrincipal AuthenticatedIdentity actor, InputStream input,
            HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var body = CustomerEmailChangeRequest.start(json, input);
        var challenge = emailChange.startEmailChange(actor, body.newEmail(), clientIp.resolve(request));
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .body(new Challenge(challenge.status(), challenge.challengeId(), challenge.expiresAt(), challenge.timing()));
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Void> complete(@AuthenticationPrincipal AuthenticatedIdentity actor, InputStream input,
            HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var body = CustomerEmailChangeRequest.completion(json, input);
        emailChange.completeEmailChange(actor, body.email(), body.verificationChallengeId(), clientIp.resolve(request));
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    record Challenge(String status, UUID challengeId, Instant expiresAt, @JsonUnwrapped OtpChallengeTiming timing) {}

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerEmailChange(context.getEnvironment());
        }
    }
}
