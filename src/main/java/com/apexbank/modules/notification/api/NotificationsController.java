package com.apexbank.modules.notification.api;

import static com.apexbank.modules.notification.application.NotificationInbox.invalidFilter;

import com.apexbank.modules.notification.application.NotificationInbox;
import com.apexbank.modules.notification.application.NotificationInbox.Filters;
import com.apexbank.modules.notification.application.NotificationInbox.Priority;
import com.apexbank.shared.notification.NotificationType;
import com.apexbank.shared.exception.ApiErrorResponse;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.exception.GlobalExceptionHandler;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.time.OffsetDateTime;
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
import org.springframework.dao.DataAccessException;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.TransactionException;
import org.springframework.util.MultiValueMap;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping(path = "/api/v1/notifications", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(NotificationsController.HttpEnabled.class)
@RequiredArgsConstructor
class NotificationsController {
    private static final Set<String> FILTERS = Set.of("page", "pageSize", "read", "priority", "notificationType", "from", "until");
    private static final Pattern UTC_TIME = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?Z");
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private final NotificationInbox inbox;
    private final GlobalExceptionHandler problems;

    @GetMapping
    ResponseEntity<NotificationInbox.Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        for (var entry : query.entrySet()) {
            if (!FILTERS.contains(entry.getKey()) || entry.getValue().size() != 1 || entry.getValue().getFirst().isBlank()) {
                throw invalidFilter();
            }
        }
        return noStore(inbox.list(actor, filters(query)));
    }

    @GetMapping("/{notificationId}")
    ResponseEntity<NotificationInbox.Item> item(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                @PathVariable String notificationId, HttpServletRequest request,
                                                @RequestParam MultiValueMap<String, String> query) {
        noParameters(request, query);
        return noStore(inbox.get(actor, id(notificationId)));
    }

    @PostMapping("/{notificationId}/read")
    ResponseEntity<NotificationInbox.Item> markRead(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                    @PathVariable String notificationId, HttpServletRequest request,
                                                    @RequestParam MultiValueMap<String, String> query) {
        noParameters(request, query);
        return noStore(inbox.markRead(actor, id(notificationId)));
    }

    @PostMapping("/read-all")
    ResponseEntity<NotificationInbox.ReadAll> markAllRead(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                        HttpServletRequest request,
                                                        @RequestParam MultiValueMap<String, String> query) {
        noParameters(request, query);
        return noStore(inbox.markAllRead(actor));
    }

    @GetMapping("/unread-count")
    ResponseEntity<NotificationInbox.UnreadCount> unreadCount(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                                             HttpServletRequest request,
                                                             @RequestParam MultiValueMap<String, String> query) {
        noParameters(request, query);
        return noStore(inbox.unreadCount(actor));
    }

    @ExceptionHandler(ApexBankException.class)
    ResponseEntity<ApiErrorResponse> notificationProblem(ApexBankException failure, HttpServletRequest request) {
        var problem = failure.getStatus() == HttpStatus.FORBIDDEN
                ? new ApexBankException("NOTIFICATION_ACCESS_DENIED", HttpStatus.FORBIDDEN, "Notification access denied.")
                : failure;
        return problems.handleApexBankException(problem, request);
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiErrorResponse> operationFailed(HttpServletRequest request) {
        return problems.handleApexBankException(new ApexBankException("NOTIFICATION_OPERATION_FAILED",
                HttpStatus.INTERNAL_SERVER_ERROR, "Notification operation failed."), request);
    }

    private static Filters filters(MultiValueMap<String, String> query) {
        try {
            String priority = query.getFirst("priority");
            String type = query.getFirst("notificationType");
            return new Filters(number(query.getFirst("page"), 0), number(query.getFirst("pageSize"), 20),
                    read(query.getFirst("read")), priority == null ? null : Priority.valueOf(priority),
                    type == null ? null : NotificationType.valueOf(type), utc(query.getFirst("from")), utc(query.getFirst("until")));
        } catch (IllegalArgumentException | DateTimeParseException malformed) {
            throw invalidFilter();
        }
    }

    private static Boolean read(String value) {
        return switch (value) {
            case null -> null;
            case "true" -> true;
            case "false" -> false;
            default -> throw invalidFilter();
        };
    }

    private static OffsetDateTime utc(String value) {
        if (value == null) {
            return null;
        }
        if (!UTC_TIME.matcher(value).matches()) {
            throw invalidFilter();
        }
        if (value.startsWith("0000-")) {
            throw invalidFilter();
        }
        return OffsetDateTime.parse(value);
    }

    private static int number(String value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (!value.matches("[0-9]{1,4}")) {
            throw invalidFilter();
        }
        return Integer.parseInt(value);
    }

    private static UUID id(String input) {
        if (!UUID_TEXT.matcher(input).matches()) {
            throw invalidFilter();
        }
        return UUID.fromString(input);
    }

    private static void noParameters(HttpServletRequest request, MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (!query.isEmpty() || request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null) {
            throw invalidFilter();
        }
    }

    private static <T> ResponseEntity<T> noStore(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.notifications(context.getEnvironment());
        }
    }
}
