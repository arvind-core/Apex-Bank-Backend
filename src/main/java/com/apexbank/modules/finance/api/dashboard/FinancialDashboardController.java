package com.apexbank.modules.finance.api.dashboard;

import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialDashboard.Dates;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialActivity;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialActivity.Query;
import com.apexbank.modules.finance.application.dashboard.ReadFinancialActivity.Sort;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Status;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction.Type;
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
    private static final Set<String> DATES = Set.of("from", "until");
    private static final Set<String> ACTIVITY = Set.of("from", "until", "transactionType", "branchId", "status",
            "sort", "page", "pageSize");
    private static final Pattern ISO_DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern UNSIGNED = Pattern.compile("[0-9]{1,10}");
    private final ReadFinancialDashboard dashboard;
    private final ReadFinancialActivity activity;

    @GetMapping("/financial-summary")
    ResponseEntity<ReadFinancialDashboard.BankSummary> bank(@AuthenticationPrincipal AuthenticatedIdentity actor,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> parameters) {
        AuthBrowserOrigin.requireSameOrigin(request);
        validate(parameters, DATES);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(dashboard.bank(actor, dates(parameters)));
    }

    @GetMapping("/branches/{branchId}/financial")
    ResponseEntity<ReadFinancialDashboard.BranchSummary> branch(@AuthenticationPrincipal AuthenticatedIdentity actor,
            HttpServletRequest request, @PathVariable String branchId, @RequestParam MultiValueMap<String, String> parameters) {
        AuthBrowserOrigin.requireSameOrigin(request);
        validate(parameters, DATES);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(dashboard.branch(actor, id(branchId), dates(parameters)));
    }

    @GetMapping("/financial-activity")
    ResponseEntity<ReadFinancialActivity.Page> activity(@AuthenticationPrincipal AuthenticatedIdentity actor,
            HttpServletRequest request, @RequestParam MultiValueMap<String, String> parameters) {
        AuthBrowserOrigin.requireSameOrigin(request);
        validate(parameters, ACTIVITY);
        String branch = parameters.getFirst("branchId");
        String sort = parameters.getFirst("sort");
        var order = switch (sort == null ? "transactionAt,desc" : sort) {
            case "transactionAt,asc" -> Sort.ASCENDING;
            case "transactionAt,desc" -> Sort.DESCENDING;
            default -> throw Query.invalid();
        };
        Status status = exact(Status.class, parameters.getFirst("status"));
        var query = new Query(dates(parameters), exact(Type.class, parameters.getFirst("transactionType")),
                branch == null ? null : id(branch), status == null ? Status.SUCCESS : status,
                number(parameters.getFirst("page"), 0), number(parameters.getFirst("pageSize"), 20), order);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(activity.list(actor, query));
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

    private static void validate(MultiValueMap<String, String> parameters, Set<String> allowed) {
        if (!allowed.containsAll(parameters.keySet()) || parameters.values().stream().anyMatch(v -> v.size() != 1)) {
            throw new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid financial dashboard parameters.");
        }
    }

    private static Dates dates(MultiValueMap<String, String> parameters) {
        return new Dates(date(parameters.getFirst("from")), date(parameters.getFirst("until")));
    }

    private static <E extends Enum<E>> E exact(Class<E> type, String value) {
        if (value == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException ignored) {
            throw Query.invalid();
        }
    }

    private static int number(String value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (!UNSIGNED.matcher(value).matches()) {
            throw Query.invalid();
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            throw Query.invalid();
        }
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
