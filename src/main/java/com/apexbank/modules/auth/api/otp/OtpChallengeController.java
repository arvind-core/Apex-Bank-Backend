package com.apexbank.modules.auth.api.otp;

import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService.ResendResponse;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService.VerificationResponse;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.core.env.Environment;
import java.io.IOException;
import org.springframework.http.HttpStatus;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import java.util.UUID;
import java.util.function.Supplier;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(
        path = "/api/v1/auth/challenges",
        produces = MediaType.APPLICATION_JSON_VALUE
)
@ConditionalOnWebApplication(
        type = ConditionalOnWebApplication.Type.SERVLET
)
@ConditionalOnProperty(
        prefix = "apexbank.auth.otp",
        name = "enabled",
        havingValue = "true",
        matchIfMissing = false
)
public class OtpChallengeController {

    private final OtpChallengeApplicationService
            applicationService;

    private final OtpClientIpResolver clientIpResolver;
    private final Environment environment;

    OtpChallengeController(
            OtpChallengeApplicationService applicationService,
            OtpClientIpResolver clientIpResolver,
            Environment environment
    ) {

        this.applicationService = applicationService;
        this.clientIpResolver = clientIpResolver;
        this.environment = environment;
    }

    @PostMapping(
            path = "/{challengeId}/verify",
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<VerificationResponse> verify(
            @PathVariable("challengeId") String challengeId,
            @Valid @RequestBody VerifyChallengeRequest body,
            @AuthenticationPrincipal AuthenticatedIdentity actor,
            HttpServletRequest request
    ) {

        UUID reference =
                ChallengeReferenceParser.parse(challengeId);

        String code = body.validatedCode();

        String clientIp =
                clientIpResolver.resolve(request);

        boolean recoveryAllowed = AuthHttpActivation.recovery(environment);
        boolean passwordChangeAllowed = AuthHttpActivation.passwordChange(environment);
        Supplier<UUID> passwordOwner = () -> {
            if (!passwordChangeAllowed || actor == null || !"CUSTOMER".equals(actor.role())) {
                return null;
            }
            AuthBrowserOrigin.requireSameOrigin(request);
            return actor.userId();
        };
        boolean registrationAllowed = AuthHttpActivation.registration(environment);
        VerificationResponse response;
        boolean emailChangeAllowed = AuthHttpActivation.customerEmailChange(environment);
        boolean telegramAllowed = AuthHttpActivation.customerTelegram(environment);
        if (emailChangeAllowed || telegramAllowed) {
            Supplier<AuthenticatedIdentity> customer = () -> authenticatedCustomer(actor, request);
            response = applicationService.verifyWithEmailChange(reference, code, clientIp, registrationAllowed,
                    recoveryAllowed, passwordOwner, emailChangeAllowed ? customer : null, telegramAllowed ? customer : null);
        } else if (recoveryAllowed || passwordChangeAllowed) {
            response = applicationService.verifyEnabled(reference, code, clientIp, registrationAllowed,
                    recoveryAllowed, passwordOwner);
        } else {
            response = applicationService.verify(reference, code, clientIp);
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    @PostMapping("/{challengeId}/resend")
    public ResponseEntity<ResendResponse> resend(
            @PathVariable("challengeId") String challengeId,
            @AuthenticationPrincipal AuthenticatedIdentity actor,
            HttpServletRequest request
    ) {

        UUID reference =
                ChallengeReferenceParser.parse(challengeId);

        requireEmptyBody(request);

        String clientIp =
                clientIpResolver.resolve(request);

        boolean registrationAllowed = AuthHttpActivation.registration(environment);
        boolean loginAllowed = AuthHttpActivation.login(environment);
        boolean recoveryAllowed = AuthHttpActivation.recovery(environment);
        ResendResponse response;
        boolean emailChangeAllowed = AuthHttpActivation.customerEmailChange(environment);
        boolean telegramAllowed = AuthHttpActivation.customerTelegram(environment);
        if (emailChangeAllowed || telegramAllowed) {
            Supplier<AuthenticatedIdentity> customer = () -> authenticatedCustomer(actor, request);
            response = applicationService.resendWithEmailChange(reference, clientIp, registrationAllowed, loginAllowed,
                    recoveryAllowed, emailChangeAllowed ? customer : null, telegramAllowed ? customer : null);
        } else if (recoveryAllowed) {
            response = applicationService.resendWithRecovery(reference, clientIp, registrationAllowed, loginAllowed);
        } else {
            response = applicationService.resend(reference, clientIp, registrationAllowed, loginAllowed);
        }

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    private static AuthenticatedIdentity authenticatedCustomer(AuthenticatedIdentity actor, HttpServletRequest request) {
        if (actor == null || !"CUSTOMER".equals(actor.role())) {
            return null;
        }
        AuthBrowserOrigin.requireSameOrigin(request);
        return actor;
    }

    private static void requireEmptyBody(
            HttpServletRequest request
    ) {

        if (request.getContentLengthLong() > 0) {
            throw unexpectedRequestBody();
        }

        try {

            // Also detect bodies without a known Content-Length.
            // Do not buffer or deserialize unexpected content.
            if (request.getInputStream().read() != -1) {
                throw unexpectedRequestBody();
            }

        } catch (IOException exception) {

            throw new ApexBankException(
                    "MALFORMED_REQUEST_BODY",
                    HttpStatus.BAD_REQUEST,
                    "Request body could not be read."
            );
        }
    }

    private static ApexBankException unexpectedRequestBody() {

        return new ApexBankException(
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST,
                "The resend endpoint does not accept a request body."
        );
    }
}
