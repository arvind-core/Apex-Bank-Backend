package com.apexbank.modules.organization.api.configuration;

import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.application.PolicyCatalog;
import com.apexbank.modules.configuration.domain.BranchFundingPolicy;
import com.apexbank.modules.configuration.domain.BranchTransferValidityPolicy;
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
import java.time.format.DateTimeParseException;
import java.util.Collections;
import java.util.List;
import java.util.Set;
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
import org.springframework.util.MultiValueMap;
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
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/admin/configuration", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(DebitCardConfigurationController.HttpEnabled.class)
@RequiredArgsConstructor
class DebitCardConfigurationController {

    private static final Set<String> HISTORY_FILTERS = Set.of("settingKey", "category", "actorId", "from", "to",
            "version", "beforeVersion");

    private final ManageDebitCardConfiguration configuration;
    private final JsonMapper json;

    @GetMapping("/categories")
    List<ManageDebitCardConfiguration.Category> categories(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                            HttpServletRequest request,
                                                            @RequestParam MultiValueMap<String, String> query) {
        validateQuery(request, query, Set.of());
        return configuration.categories(actor);
    }

    @GetMapping("/categories/{category}/settings")
    List<PolicyCatalog.PolicyView> settings(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String category,
                                            HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        validateQuery(request, query, Set.of());
        return configuration.settings(actor, category);
    }

    @GetMapping("/settings/{settingKey}")
    PolicyCatalog.PolicyView current(@AuthenticationPrincipal AuthenticatedIdentity actor, @PathVariable String settingKey,
                                     HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        validateQuery(request, query, Set.of());
        return configuration.current(actor, settingKey);
    }

    @PatchMapping(path = "/settings/{settingKey}", consumes = MediaType.APPLICATION_JSON_VALUE)
    DebitCardConfiguration.Setting update(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                          @PathVariable String settingKey, HttpServletRequest request,
                                          @RequestHeader(name = "Idempotency-Key", required = false) String idempotencyKey,
                                          InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var policyType = PolicyCatalog.writableType(settingKey);
        var strictFields = PolicyCatalog.typedUpdateFields(settingKey);
        var reader = json.reader().with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        if (!strictFields.isEmpty()) {
            if (request.getQueryString() != null || Collections.list(request.getHeaders("Idempotency-Key")).size() > 1) {
                throw invalidQuery();
            }
            reader = reader.without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES);
        }
        JsonNode payload;
        try {
            payload = reader.readTree(input);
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
            if (!strictFields.isEmpty()) {
                requireTypedValue(payload, strictFields);
            }
            update = json.readerFor(Update.class)
                    .with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).readValue(payload);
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

    private static void requireTypedValue(JsonNode payload, List<PolicyCatalog.FieldConstraint> fields) {
        if (!payload.path("reason").isString() || !payload.path("expectedVersion").isIntegralNumber()
                || !payload.path("expectedVersion").canConvertToLong()) {
            throw new IllegalArgumentException("Reason and version have incorrect types");
        }
        var value = payload.path("value");
        for (var field : fields) {
            var node = "$".equals(field.path()) ? value : value.at("/" + field.path().replace('.', '/'));
            if (node.isNull() && field.optional()) {
                continue;
            }
            boolean valid = switch (field.inputType()) {
                case "INTEGER" -> node.isIntegralNumber() && node.canConvertToInt();
                case "DECIMAL" -> node.isNumber() && node.decimalValue().scale() <= field.fractionalDigits();
                default -> false;
            };
            if (!valid) {
                throw new IllegalArgumentException("Policy field has an incorrect type or precision");
            }
        }
    }

    @GetMapping("/history")
    List<DebitCardConfiguration.History> history(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        validateQuery(request, query, HISTORY_FILTERS);
        try {
            return configuration.history(actor, query.getFirst("settingKey"), query.getFirst("category"),
                    actorId(query.getFirst("actorId")), instant(query.getFirst("from")), instant(query.getFirst("to")),
                    positiveVersion(query.getFirst("version")), positiveVersion(query.getFirst("beforeVersion")));
        } catch (IllegalArgumentException | DateTimeParseException invalid) {
            throw invalidQuery();
        }
    }

    private static void validateQuery(HttpServletRequest request, MultiValueMap<String, String> query, Set<String> allowed) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (query.entrySet().stream().anyMatch(entry -> !allowed.contains(entry.getKey())
                || entry.getValue().size() != 1 || entry.getValue().getFirst().isBlank())) {
            throw invalidQuery();
        }
    }

    private static UUID actorId(String value) {
        if (value == null) {
            return null;
        }
        UUID actor = UUID.fromString(value);
        if (!actor.toString().equalsIgnoreCase(value)) {
            throw invalidQuery();
        }
        return actor;
    }

    private static OffsetDateTime instant(String value) {
        return value == null ? null : OffsetDateTime.parse(value);
    }

    private static Long positiveVersion(String value) {
        if (value == null) {
            return null;
        }
        if (!value.matches("[0-9]+")) {
            throw invalidQuery();
        }
        return Long.valueOf(value);
    }

    private static ApexBankException invalidQuery() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid configuration query.");
    }

    record Update(JsonNode value, Long expectedVersion, String reason) {}

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.organization(context.getEnvironment());
        }
    }
}
