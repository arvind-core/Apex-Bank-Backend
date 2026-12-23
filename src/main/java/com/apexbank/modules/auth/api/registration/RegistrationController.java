package com.apexbank.modules.auth.api.registration;

import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import com.apexbank.modules.auth.application.registration.RegistrationCompletionService;
import com.apexbank.modules.auth.application.registration.RegistrationInitiationService;
import com.apexbank.modules.auth.application.registration.RegistrationInput;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.shared.exception.ApexBankException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

import java.time.Instant;
import java.util.Enumeration;
import java.util.UUID;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(
        path = "/api/v1/auth",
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
public class RegistrationController {

    private static final String IDEMPOTENCY_KEY_HEADER =
            "Idempotency-Key";

    private final RegistrationInitiationService
            initiationService;

    private final RegistrationCompletionService
            completionService;

    private final OtpClientIpResolver clientIpResolver;

    RegistrationController(
            RegistrationInitiationService initiationService,
            RegistrationCompletionService completionService,
            OtpClientIpResolver clientIpResolver
    ) {

        this.initiationService = initiationService;
        this.completionService = completionService;
        this.clientIpResolver = clientIpResolver;
    }

    @PostMapping(
            path = "/register",
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<InitiationResponse> register(
            @Valid @RequestBody RegistrationRequest body,
            HttpServletRequest request
    ) {

        RegistrationInput input = body.toInput();

        String clientIp =
                clientIpResolver.resolve(request);

        var result = initiationService.initiate(
                input,
                clientIp
        );

        return ResponseEntity
                .status(HttpStatus.ACCEPTED)
                .cacheControl(CacheControl.noStore())
                .body(
                        new InitiationResponse(
                                result.status(),
                                result.challengeId(),
                                result.expiresAt(),
                                result.timing()
                        )
                );
    }

    @PostMapping(
            path = "/verify-registration",
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<CompletionResponse> complete(
            @Valid @RequestBody RegistrationCompletionRequest body,
            HttpServletRequest request
    ) {

        UUID verificationChallengeId =
                body.validatedChallengeId();

        String idempotencyKey =
                requireIdempotencyKey(request);

        String clientIp =
                clientIpResolver.resolve(request);

        var result = completionService.complete(
                verificationChallengeId,
                idempotencyKey,
                clientIp
        );

        return ResponseEntity
                .status(HttpStatus.CREATED)
                .cacheControl(CacheControl.noStore())
                .body(
                        new CompletionResponse(
                                result.status()
                        )
                );
    }

    private static String requireIdempotencyKey(
            HttpServletRequest request
    ) {

        Enumeration<String> values =
                request.getHeaders(IDEMPOTENCY_KEY_HEADER);

        if (values == null || !values.hasMoreElements()) {
            throw invalidIdempotencyKey();
        }

        String key = values.nextElement();

        // Reject repeated header instances, including
        // repeated identical values.
        if (values.hasMoreElements()) {
            throw invalidIdempotencyKey();
        }

        // Reuse the existing authoritative key validation.
        // Combined comma-separated values are also rejected.
        IdempotencyService.digestKey(key);

        return key;
    }

    private static ApexBankException invalidIdempotencyKey() {

        return new ApexBankException(
                "VALIDATION_FAILED",
                HttpStatus.BAD_REQUEST,
                "Exactly one valid Idempotency-Key is required."
        );
    }

    public record InitiationResponse(
            String status,
            UUID challengeId,
            Instant expiresAt,
            @JsonUnwrapped OtpChallengeTiming timing
    ) {
    }

    public record CompletionResponse(
            String status
    ) {
    }
}
