package com.apexbank.modules.account.api.mapping;

import com.apexbank.modules.account.api.AccountHttpEnabled;
import com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi;
import com.apexbank.modules.account.application.mapping.ChangeDefaultPhoneUpi.Destination;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Conditional;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(AccountHttpEnabled.class)
class DefaultPhoneUpiController {
    private final ChangeDefaultPhoneUpi change;
    private final JsonMapper json;

    @PatchMapping(path = "/api/v1/customers/me/default-upi", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Destination> map(@AuthenticationPrincipal AuthenticatedIdentity identity, HttpServletRequest request,
                                     InputStream body) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalid();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(change.map(identity, target(body)));
    }

    private UUID target(InputStream body) {
        try {
            var request = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            if (request != null && request.isObject() && request.size() == 1 && request.path("accountId").isString()) {
                String value = request.path("accountId").stringValue();
                UUID accountId = UUID.fromString(value);
                if (accountId.toString().equalsIgnoreCase(value)) {
                    return accountId;
                }
            }
        } catch (JacksonException | IllegalArgumentException invalidBody) {
            throw invalid();
        }
        throw invalid();
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "A valid target account ID is required.");
    }
}
