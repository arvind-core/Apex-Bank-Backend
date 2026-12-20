package com.apexbank.modules.dashboard.api;

import com.apexbank.modules.dashboard.application.PendingRequests;
import com.apexbank.modules.dashboard.application.PendingRequests.Filter;
import com.apexbank.modules.dashboard.application.PendingRequests.Page;
import com.apexbank.modules.dashboard.application.PendingRequests.Type;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(PendingRequestsController.HttpEnabled.class)
class PendingRequestsController {
    private static final Set<String> PARAMETERS = Set.of("requestType", "page", "pageSize", "sort");
    private final PendingRequests requests;

    @GetMapping(path = "/api/v1/customers/me/pending-requests", produces = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                              @RequestParam MultiValueMap<String, String> parameters, HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(requests.list(actor, filter(parameters)));
    }

    private static Filter filter(MultiValueMap<String, String> parameters) {
        if (!PARAMETERS.containsAll(parameters.keySet())
                || parameters.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
        String sort = parameters.getFirst("sort");
        if (sort != null && !Set.of("createdAt,desc", "createdAt,asc").contains(sort)) {
            throw invalid();
        }
        try {
            String type = parameters.getFirst("requestType");
            return new Filter(type == null ? null : Type.valueOf(type), number(parameters, "page", 0),
                    number(parameters, "pageSize", 20), "createdAt,asc".equals(sort));
        } catch (IllegalArgumentException invalidFilter) {
            throw invalid();
        }
    }

    private static int number(MultiValueMap<String, String> parameters, String name, int fallback) {
        String value = parameters.getFirst(name);
        if (value == null) {
            return fallback;
        }
        if (!value.matches("[0-9]{1,4}")) {
            throw invalid();
        }
        return Integer.parseInt(value);
    }

    private static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid pending requests query.");
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.customerPendingRequests(context.getEnvironment());
        }
    }
}
