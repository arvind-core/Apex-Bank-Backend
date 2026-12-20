package com.apexbank.modules.finance.api.dashboard;

import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping(path = "/api/v1/admin/dashboard", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(FinancialDashboardController.HttpEnabled.class)
class FinancialDashboardController {
    private static final Set<String> PARAMETERS = Set.of("from", "until");
    private static final Pattern ISO_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private final ReadFinancialDashboard dashboard;

    @GetMapping("/financial-summary")
    ResponseEntity<ReadFinancialDashboard.BankSummary> bank(@AuthenticationPrincipal AuthenticatedIdentity actor,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> parameters) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dashboard.bank(actor, dates(parameters)));
    }

    @GetMapping("/branches/{branchId}/financial")
    ResponseEntity<ReadFinancialDashboard.BranchSummary> branch(@AuthenticationPrincipal AuthenticatedIdentity actor,
            HttpServletRequest request, @PathVariable String branchId, @RequestParam MultiValueMap<String, String> parameters) {
        AuthBrowserOrigin.requireSameOrigin(request);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(dashboard.branch(actor, id(branchId), dates(parameters)));
    }

    private static UUID id(String input) {
        try {
            UUID id = UUID.fromString(input);
            if (id.toString().equalsIgnoreCase(input)) {
                return id;
            }
        } catch (IllegalArgumentException ignored) {
            // Use the same sanitized error for every malformed identifier.
        }
        throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid branch identifier.");
    }

    private static Dates dates(MultiValueMap<String, String> parameters) {
        if (!PARAMETERS.containsAll(parameters.keySet()) || parameters.values().stream().anyMatch(v -> v.size() != 1)) {
            throw Dates.invalid();
        }
        return new Dates(date(parameters.getFirst("from")), date(parameters.getFirst("until")));
    }

    private static LocalDate date(String value) {
        if (value == null) {
            return null;
        }
        if (!ISO_DATE.matcher(value).matches()) {
            throw Dates.invalid();
        }
        try {
            return LocalDate.parse(value);
        } catch (DateTimeParseException ignored) {
            throw Dates.invalid();
        }
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.adminFinancialDashboard(context.getEnvironment());
        }
    }
}
