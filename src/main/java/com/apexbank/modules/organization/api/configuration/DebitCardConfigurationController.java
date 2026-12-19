package com.apexbank.modules.organization.api.configuration;

import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.BranchFundingPolicy;
import com.apexbank.modules.configuration.domain.BranchTransferValidityPolicy;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.configuration.domain.LoanValidityPolicy;
import com.apexbank.modules.configuration.domain.ProfileChangeValidityPolicy;
import com.apexbank.modules.configuration.domain.TrustScorePolicy;
import com.apexbank.modules.organization.application.configuration.ManageDebitCardConfiguration;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/admin/configuration", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(DebitCardConfigurationController.HttpEnabled.class)
@RequiredArgsConstructor
class DebitCardConfigurationController {

    private final ManageDebitCardConfiguration configuration;
    private final JsonMapper json;

    @GetMapping("/categories")
    List<ManageDebitCardConfiguration.Category> categories(@AuthenticationPrincipal AuthenticatedIdentity actor) {
        return configuration.categories(actor);
    }

    @GetMapping("/categories/{category}/settings")
    List<DebitCardConfiguration.Setting> settings(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                 @PathVariable String category) {
        return configuration.settings(actor, category);
    }

    @GetMapping("/settings/{settingKey}")
    DebitCardConfiguration.Setting current(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                           @PathVariable String settingKey) {
        return configuration.current(actor, settingKey);
    }

    @PatchMapping(path = "/settings/{settingKey}", consumes = MediaType.APPLICATION_JSON_VALUE)
    DebitCardConfiguration.Setting update(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                          @PathVariable String settingKey, HttpServletRequest request,
                                          @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                          InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        JsonNode payload;
        try {
            payload = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(input);
        } catch (JacksonException malformed) {
            throw new ApexBankException("MALFORMED_REQUEST_BODY", HttpStatus.BAD_REQUEST,
                    "Request body is missing or malformed.");
        }
        if (payload == null || !payload.isObject()) {
            throw new ApexBankException("MALFORMED_REQUEST_BODY", HttpStatus.BAD_REQUEST,
                    "Request body is missing or malformed.");
        }
        Update update;
        Object policy;
        try {
            update = json.readerFor(Update.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(payload);
            var policyType = switch (settingKey) {
                case DebitCardConfiguration.CREDIT_KEY -> CreditCardPolicy.class;
                case DebitCardConfiguration.TRUST_SCORE_KEY -> TrustScorePolicy.class;
                case DebitCardConfiguration.LOAN_VALIDITY_KEY -> LoanValidityPolicy.class;
                case DebitCardConfiguration.BRANCH_TRANSFER_KEY -> BranchTransferValidityPolicy.class;
                case DebitCardConfiguration.PROFILE_CHANGE_KEY -> ProfileChangeValidityPolicy.class;
                case DebitCardConfiguration.BRANCH_FUNDING_KEY -> BranchFundingPolicy.class;
                default -> DebitCardPolicy.class;
            };
            if ((policyType == TrustScorePolicy.class || policyType == LoanValidityPolicy.class
                    || policyType == BranchTransferValidityPolicy.class || policyType == ProfileChangeValidityPolicy.class) && (!payload.path("expectedVersion").isIntegralNumber()
                    || update.value() == null || !update.value().isObject()
                    || update.value().valueStream().anyMatch(weight -> !weight.isIntegralNumber()))) {
                throw new IllegalArgumentException("Policy values and version must be integers");
            }
            if (policyType == BranchFundingPolicy.class && (!payload.path("expectedVersion").isIntegralNumber()
                    || update.value() == null || !update.value().isObject()
                    || update.value().valueStream().anyMatch(bound -> !bound.isNumber()))) {
                throw new IllegalArgumentException("Branch funding limits must be numeric");
            }
            policy = update.value() == null || update.value().isNull() ? null : json.readerFor(policyType)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(update.value());
        } catch (JacksonException | IllegalArgumentException invalid) {
            throw new ApexBankException("INVALID_CONFIGURATION_VALUE", HttpStatus.UNPROCESSABLE_CONTENT,
                    "Provide a complete policy with valid values.");
        }
        return configuration.update(actor, settingKey, policy, update.expectedVersion(), update.reason(), idempotencyKey);
    }

    @GetMapping("/history")
    List<DebitCardConfiguration.History> history(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                @RequestParam(required = false) String settingKey,
                                                @RequestParam(required = false) String category,
                                                @RequestParam(required = false) UUID actorId,
                                                @RequestParam(required = false) OffsetDateTime from,
                                                @RequestParam(required = false) OffsetDateTime to,
                                                @RequestParam(required = false) Long version,
                                                @RequestParam(required = false) Long beforeVersion) {
        return configuration.history(actor, settingKey, category, actorId, from, to, version, beforeVersion);
    }

    record Update(JsonNode value, Long expectedVersion, String reason) {}

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}
