package com.apexbank.modules.organization.api.query;

import com.apexbank.modules.organization.application.query.ManagerDashboardViews.WorkType;
import com.apexbank.modules.organization.application.query.OrganizationQueries.AssignmentFilter;
import com.apexbank.modules.organization.application.query.OrganizationQueries.AssignmentQuery;
import com.apexbank.modules.organization.application.query.OrganizationQueries.AssignmentSort;
import com.apexbank.modules.organization.application.query.OrganizationQueries.BranchQuery;
import com.apexbank.modules.organization.application.query.OrganizationQueries.BranchSort;
import com.apexbank.modules.organization.application.query.OrganizationQueries.ManagerQuery;
import com.apexbank.modules.organization.application.query.OrganizationQueries.ManagerSort;
import com.apexbank.modules.organization.application.query.OrganizationQueries.PageRequest;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers.ActivityQuery;
import com.apexbank.modules.organization.application.query.ReadManagerCustomers.ActivityType;
import com.apexbank.shared.exception.ApexBankException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.util.MultiValueMap;

final class OrganizationRequest {
    private static final Pattern UNSIGNED = Pattern.compile("[0-9]{1,10}");

    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");

    private OrganizationRequest() {}

    static BranchQuery branches(MultiValueMap<String, String> input) {
        validate(input, Set.of("page", "pageSize", "sort", "status", "q"));
        var sort = sort(input, BranchSort.branchCode, true);
        return new BranchQuery(page(input, sort.ascending()),
                allowed(input.getFirst("status"), Set.of("ACTIVE", "INACTIVE", "CLOSED")),
                search(input), sort.field());
    }

    static ManagerQuery managers(MultiValueMap<String, String> input) {
        validate(input, Set.of("page", "pageSize", "sort", "status", "q", "assignment"));
        var sort = sort(input, ManagerSort.employeeNumber, true);
        return new ManagerQuery(page(input, sort.ascending()),
                allowed(input.getFirst("status"), Set.of("ACTIVE", "DEACTIVATION_SCHEDULED", "INACTIVE")),
                search(input), sort.field(), enumValue(AssignmentFilter.class, input.getFirst("assignment")));
    }

    static AssignmentQuery assignments(MultiValueMap<String, String> input) {
        validate(input, Set.of("page", "pageSize", "sort", "status"));
        var sort = sort(input, AssignmentSort.assignedAt, false);
        return new AssignmentQuery(page(input, sort.ascending()),
                allowed(input.getFirst("status"), Set.of("ACTIVE", "ENDED")), sort.field());
    }

    static CustomerQuery customers(MultiValueMap<String, String> input) {
        validate(input, Set.of("page", "pageSize", "sort", "q"));
        var order = sort(input, CustomerSort.displayName, true);
        String raw = input.getFirst("q");
        if (raw != null && (raw.codePointCount(0, raw.length()) > 100 || raw.codePoints().anyMatch(Character::isISOControl))) {
            throw invalid();
        }
        return new CustomerQuery(boundedPage(input, order.ascending()), search(input, true));
    }

    static WorkQueueQuery workQueue(MultiValueMap<String, String> input) {
        validate(input, Set.of("type", "page", "pageSize"));
        return new WorkQueueQuery(enumValue(WorkType.class, input.getFirst("type")), boundedPage(input, true));
    }

    record WorkQueueQuery(WorkType type, PageRequest page) {}

    static ActivityQuery activity(MultiValueMap<String, String> input) {
        validate(input, Set.of("page", "pageSize", "sort", "customerId", "accountId", "activityType", "from", "until"));
        var order = sort(input, ActivitySort.transactionAt, false);
        LocalDate from = date(input.getFirst("from"));
        LocalDate until = date(input.getFirst("until"));
        if (from != null && until != null && from.isAfter(until)) {
            throw invalid();
        }
        String customer = input.getFirst("customerId");
        String account = input.getFirst("accountId");
        return new ActivityQuery(customer == null ? null : id(customer), account == null ? null : id(account),
                enumValue(ActivityType.class, input.getFirst("activityType")), from, until, boundedPage(input, order.ascending()));
    }

    private static LocalDate date(String input) {
        if (input == null) {
            return null;
        }
        if (!DATE.matcher(input).matches() || input.startsWith("0000")) {
            throw invalid();
        }
        try {
            return LocalDate.parse(input);
        } catch (DateTimeParseException ex) {
            throw invalid();
        }
    }

    private enum ActivitySort { transactionAt }

    private static PageRequest boundedPage(MultiValueMap<String, String> input, boolean ascending) {
        var page = page(input, ascending);
        if (page.page() > 1000) {
            throw invalid();
        }
        return page;
    }

    record CustomerQuery(PageRequest page, String search) {}

    private enum CustomerSort { displayName }

    static void requireEmpty(MultiValueMap<String, String> input) {
        validate(input, Set.of());
    }

    static UUID id(String value) {
        try {
            UUID id = UUID.fromString(value);
            if (id.toString().equalsIgnoreCase(value)) {
                return id;
            }
        } catch (IllegalArgumentException exception) {
            throw invalid();
        }
        throw invalid();
    }

    private static void validate(MultiValueMap<String, String> input, Set<String> allowed) {
        if (!allowed.containsAll(input.keySet()) || input.values().stream().anyMatch(values -> values.size() != 1)) {
            throw invalid();
        }
    }

    private static PageRequest page(MultiValueMap<String, String> input, boolean ascending) {
        int page = number(input.getFirst("page"), 0);
        int size = number(input.getFirst("pageSize"), 20);
        if (size < 1 || size > 100) {
            throw invalid();
        }
        return new PageRequest(page, size, ascending);
    }

    private static int number(String input, int fallback) {
        if (input == null) {
            return fallback;
        }
        if (!UNSIGNED.matcher(input).matches()) {
            throw invalid();
        }
        try {
            return Integer.parseInt(input);
        } catch (NumberFormatException exception) {
            throw invalid();
        }
    }

    private static <T extends Enum<T>> Order<T> sort(MultiValueMap<String, String> input, T fallback,
                                                    boolean defaultAscending) {
        String requested = input.getFirst("sort");
        if (requested == null) {
            return new Order<>(fallback, defaultAscending);
        }
        String[] parts = requested.split(",", -1);
        if (parts.length != 2 || !Set.of("asc", "desc").contains(parts[1])) {
            throw invalid();
        }
        return new Order<>(enumValue(fallback.getDeclaringClass(), parts[0]), "asc".equals(parts[1]));
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, String value) {
        if (value == null) {
            return null;
        }
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException exception) {
            throw invalid();
        }
    }

    private static String search(MultiValueMap<String, String> input) {
        return search(input, false);
    }

    private static String search(MultiValueMap<String, String> input, boolean countCodePoints) {
        String text = input.getFirst("q");
        if (text == null) {
            return null;
        }
        String value = text.strip();
        if (value.isBlank() || (countCodePoints ? value.codePointCount(0, value.length()) : value.length()) > 100 || value.codePoints().allMatch(Character::isSpaceChar)
                || value.codePoints().anyMatch(point -> Character.isISOControl(point)
                || point >= Character.MIN_SURROGATE && point <= Character.MAX_SURROGATE)) {
            throw invalid();
        }
        return value;
    }

    private static String allowed(String value, Set<String> choices) {
        if (value != null && !choices.contains(value)) {
            throw invalid();
        }
        return value;
    }

    static ApexBankException invalid() {
        return new ApexBankException("VALIDATION_FAILED", HttpStatus.BAD_REQUEST, "Invalid organization request.");
    }

    private record Order<T>(T field, boolean ascending) {}
}
