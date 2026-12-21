package com.apexbank.modules.statement.api;

import static com.apexbank.modules.statement.application.Statements.invalidRequest;

import com.apexbank.modules.statement.application.StatementFileAccess;
import com.apexbank.modules.statement.application.StatementFileAccess.ResendAccepted;
import com.apexbank.modules.statement.application.Statements;
import com.apexbank.modules.statement.domain.StatementRequest.Accepted;
import com.apexbank.modules.statement.domain.StatementRequest.Criteria;
import com.apexbank.modules.statement.domain.StatementRequest.Direction;
import com.apexbank.modules.statement.domain.StatementRequest.Filters;
import com.apexbank.modules.statement.domain.StatementRequest.Format;
import com.apexbank.modules.statement.domain.StatementRequest.Metadata;
import com.apexbank.modules.statement.domain.StatementRequest.Page;
import com.apexbank.modules.statement.domain.StatementRequest.Status;
import com.apexbank.shared.exception.ApiErrorResponse;
import com.apexbank.shared.exception.GlobalExceptionHandler;
import com.apexbank.shared.security.AuthBrowserOrigin;
import com.apexbank.shared.security.AuthHttpActivation;
import com.apexbank.shared.security.AuthenticatedIdentity;
import jakarta.servlet.http.HttpServletRequest;
import java.io.InputStream;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collections;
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
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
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
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@RestController
@RequestMapping(path = "/api/v1/statements", produces = MediaType.APPLICATION_JSON_VALUE)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@Conditional(StatementsController.HttpEnabled.class)
@RequiredArgsConstructor
class StatementsController {
    private static final Set<String> BODY_FIELDS = Set.of("accountIds", "format", "from", "until", "direction");
    private static final Set<String> LIST_FIELDS = Set.of("status", "format", "from", "until", "page", "pageSize", "sort");
    private static final Pattern UUID_TEXT = Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final Pattern DATE = Pattern.compile("[0-9]{4}-[0-9]{2}-[0-9]{2}");
    private static final Pattern UTC = Pattern.compile(
            "[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(?:\\.[0-9]{1,9})?Z");
    private final Statements statements;
    private final StatementFileAccess files;
    private final JsonMapper json;
    private final GlobalExceptionHandler problems;

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    ResponseEntity<Accepted> create(@AuthenticationPrincipal AuthenticatedIdentity actor,
                                    HttpServletRequest request, InputStream input) {
        AuthBrowserOrigin.requireSameOrigin(request);
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (request.getQueryString() != null || keys.size() != 1 || !keys.getFirst().matches("[A-Za-z0-9._~-]{1,128}")) {
            throw invalidRequest();
        }
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore())
                .body(statements.create(actor, keys.getFirst(), criteria(input)));
    }

    @GetMapping
    ResponseEntity<Page> list(@AuthenticationPrincipal AuthenticatedIdentity actor,
                              HttpServletRequest request, @RequestParam MultiValueMap<String, String> query) {
        AuthBrowserOrigin.requireSameOrigin(request);
        for (var entry : query.entrySet()) {
            if (!LIST_FIELDS.contains(entry.getKey()) || entry.getValue().size() != 1 || entry.getValue().getFirst().isBlank()) {
                throw invalidRequest();
            }
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(statements.list(actor, filters(query)));
    }

    @GetMapping("/{statementRequestId}")
    ResponseEntity<Metadata> detail(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                    @PathVariable String statementRequestId) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null) {
            throw invalidRequest();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(statements.detail(actor, id(statementRequestId)));
    }

    @GetMapping(path = "/{statementRequestId}/file", produces = {MediaType.APPLICATION_PDF_VALUE, "text/csv"})
    ResponseEntity<byte[]> download(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                    @PathVariable String statementRequestId) {
        noParameters(request);
        var file = files.download(actor, id(statementRequestId));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore().cachePrivate())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.filename()).build().toString())
                .contentType(MediaType.parseMediaType(file.mediaType()))
                .contentLength(file.bytes().length).body(file.bytes());
    }

    @PostMapping("/{statementRequestId}/resend")
    ResponseEntity<ResendAccepted> resend(@AuthenticationPrincipal AuthenticatedIdentity actor, HttpServletRequest request,
                                         @PathVariable String statementRequestId) {
        noParameters(request);
        var keys = Collections.list(request.getHeaders("Idempotency-Key"));
        if (keys.size() > 1 || !keys.isEmpty() && !keys.getFirst().matches("[A-Za-z0-9._~-]{1,128}")) {
            throw invalidRequest();
        }
        return ResponseEntity.accepted().cacheControl(CacheControl.noStore().cachePrivate())
                .body(files.resend(actor, id(statementRequestId), keys.isEmpty() ? null : keys.getFirst()));
    }

    private static void noParameters(HttpServletRequest request) {
        AuthBrowserOrigin.requireSameOrigin(request);
        if (request.getQueryString() != null || request.getContentLengthLong() > 0 || request.getHeader("Transfer-Encoding") != null) {
            throw invalidRequest();
        }
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    ResponseEntity<ApiErrorResponse> unavailable(HttpServletRequest request) {
        return problems.handleApexBankException(Statements.unavailable(), request);
    }

    private Criteria criteria(InputStream input) {
        try {
            var body = json.reader().with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(input);
            if (body == null || !body.isObject() || !BODY_FIELDS.containsAll(body.propertyNames())
                    || !body.path("accountIds").isArray()) {
                throw invalidRequest();
            }
            var accounts = new ArrayList<UUID>();
            for (var node : body.path("accountIds")) {
                accounts.add(id(text(node)));
            }
            var direction = body.has("direction") ? Direction.valueOf(text(body.path("direction"))) : Direction.ALL;
            return new Criteria(accounts, Format.valueOf(text(body.path("format"))),
                    date(text(body.path("from"))), date(text(body.path("until"))), direction);
        } catch (JacksonException | IllegalArgumentException | DateTimeParseException malformed) {
            throw invalidRequest();
        }
    }

    private static Filters filters(MultiValueMap<String, String> query) {
        try {
            String status = query.getFirst("status");
            String format = query.getFirst("format");
            boolean oldestFirst = switch (query.getFirst("sort")) {
                case null -> false;
                case "requestedAt,desc" -> false;
                case "requestedAt,asc" -> true;
                default -> throw invalidRequest();
            };
            return new Filters(status == null ? null : Status.valueOf(status), format == null ? null : Format.valueOf(format),
                    timestamp(query.getFirst("from")), timestamp(query.getFirst("until")), number(query.getFirst("page"), 0),
                    number(query.getFirst("pageSize"), 20), oldestFirst);
        } catch (IllegalArgumentException | DateTimeParseException malformed) {
            throw invalidRequest();
        }
    }

    private static String text(JsonNode value) {
        if (!value.isString()) {
            throw invalidRequest();
        }
        return value.stringValue();
    }

    private static UUID id(String value) {
        if (!UUID_TEXT.matcher(value).matches()) {
            throw invalidRequest();
        }
        return UUID.fromString(value);
    }

    private static LocalDate date(String value) {
        if (!DATE.matcher(value).matches() || value.startsWith("0000-")) {
            throw invalidRequest();
        }
        return LocalDate.parse(value);
    }

    private static Instant timestamp(String value) {
        if (value == null) {
            return null;
        }
        if (!UTC.matcher(value).matches() || value.startsWith("0000-")) {
            throw invalidRequest();
        }
        return OffsetDateTime.parse(value).toInstant();
    }

    private static int number(String value, int fallback) {
        if (value == null) {
            return fallback;
        }
        if (!value.matches("[0-9]{1,4}")) {
            throw invalidRequest();
        }
        return Integer.parseInt(value);
    }

    static class HttpEnabled implements Condition {
        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            return AuthHttpActivation.statements(context.getEnvironment());
        }
    }
}
