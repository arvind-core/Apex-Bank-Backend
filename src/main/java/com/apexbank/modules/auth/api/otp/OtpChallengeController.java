package com.apexbank.modules.auth.api.otp;

import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService.ResendResponse;
import com.apexbank.modules.auth.application.otp.OtpChallengeApplicationService.VerificationResponse;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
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

    private static final Pattern UUID_FORMAT =
            Pattern.compile(
                    "[0-9a-fA-F]{8}-"
                            + "[0-9a-fA-F]{4}-"
                            + "[0-9a-fA-F]{4}-"
                            + "[0-9a-fA-F]{4}-"
                            + "[0-9a-fA-F]{12}"
            );

    private final OtpChallengeApplicationService applicationService;
    private final OtpClientIpResolver clientIpResolver;

    OtpChallengeController(
            OtpChallengeApplicationService applicationService,
            OtpClientIpResolver clientIpResolver
    ) {
        this.applicationService = applicationService;
        this.clientIpResolver = clientIpResolver;
    }

    @PostMapping(
            path = "/{challengeId}/verify",
            consumes = MediaType.APPLICATION_JSON_VALUE
    )
    public ResponseEntity<VerificationResponse> verify(
            @PathVariable("challengeId") String challengeId,
            @Valid @RequestBody VerifyChallengeRequest body,
            HttpServletRequest request
    ) {

        UUID reference = parseReference(challengeId);

        String code = body.validatedCode();

        String clientIp = clientIpResolver.resolve(request);

        VerificationResponse response =
                applicationService.verify(
                        reference,
                        code,
                        clientIp
                );

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    @PostMapping("/{challengeId}/resend")
    public ResponseEntity<ResendResponse> resend(
            @PathVariable("challengeId") String challengeId,
            HttpServletRequest request
    ) {

        UUID reference = parseReference(challengeId);

        String clientIp = clientIpResolver.resolve(request);

        ResendResponse response =
                applicationService.resend(
                        reference,
                        clientIp
                );

        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(response);
    }

    private static UUID parseReference(String value) {

        if (value == null
                || !UUID_FORMAT.matcher(value).matches()) {

            throw new ApexBankException(
                    "VALIDATION_FAILED",
                    HttpStatus.BAD_REQUEST,
                    "A valid challenge identifier is required."
            );
        }

        return UUID.fromString(value);
    }
}