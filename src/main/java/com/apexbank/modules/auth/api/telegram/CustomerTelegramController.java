package com.apexbank.modules.auth.api.telegram;

import com.apexbank.modules.auth.api.security.ChallengeReferenceParser;
import com.apexbank.modules.auth.application.otp.CustomerTelegramLink;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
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
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/customers/me/telegram-link", produces = MediaType.APPLICATION_JSON_VALUE)
@Conditional(CustomerTelegramController.Enabled.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@RequiredArgsConstructor
class CustomerTelegramController {
    private static final JsonMapper JSON = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private final CustomerTelegramLink links;
    private final Environment environment;

    @PostMapping
    ResponseEntity<?> link(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request) {
        String ip = direct(request);
        UUID proof = proof(request, true);
        return proof == null ? response(HttpStatus.ACCEPTED).body(links.start(actor, false, ip))
                : response(HttpStatus.CREATED).body(links.begin(actor, proof, ip));
    }

    @PostMapping("/unlink")
    ResponseEntity<?> unlink(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request) {
        String ip = direct(request);
        UUID proof = proof(request, true);
        if (proof == null) {
            return response(HttpStatus.ACCEPTED).body(links.start(actor, true, ip));
        }
        links.unlink(actor, proof, ip);
        return response(HttpStatus.NO_CONTENT).build();
    }

    @PostMapping("/verify")
    ResponseEntity<?> verify(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request) {
        String ip = direct(request);
        proof(request, false);
        return links.verify(actor, ip) ? response(HttpStatus.OK).body(new Linked("LINKED", new Telegram(true)))
                : response(HttpStatus.ACCEPTED).body(new Pending("PENDING"));
    }

    private String direct(HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        return AuthHttpActivation.requireTrustedClientIp(environment, request);
    }

    private static UUID proof(HttpServletRequest request, boolean permitsProof) {
        try {
            byte[] input = request.getInputStream().readNBytes(257);
            if (input.length == 0) {
                return null;
            }
            if (!permitsProof || input.length > 256 || request.getContentType() == null
                    || !MediaType.APPLICATION_JSON.isCompatibleWith(MediaType.parseMediaType(request.getContentType()))) {
                throw invalid();
            }
            var body = JSON.readTree(input);
            if (!body.isObject() || body.size() > 1) {
                throw invalid();
            }
            if (body.isEmpty()) {
                return null;
            }
            var reference = body.path("verificationChallengeId");
            if (!reference.isString()) {
                throw invalid();
            }
            return ChallengeReferenceParser.parse(reference.asText());
        } catch (IOException | JacksonException | IllegalArgumentException malformed) {
            throw invalid();
        }
    }

    private static ResponseEntity.BodyBuilder response(HttpStatus status) {
        return ResponseEntity.status(status).cacheControl(CacheControl.noStore());
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid Telegram linkage request.");
    }

    record Linked(String status, Telegram telegram) {}
    record Telegram(boolean linked) {}
    record Pending(String status) {}

    static class Enabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerTelegram(context.getEnvironment());
        }
    }
}
