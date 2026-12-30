package com.apexbank.modules.statement.application;

import com.apexbank.modules.account.application.query.AccountAccess;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Scope;
import com.apexbank.modules.idempotency.application.execution.IdempotencyService.Snapshot;
import com.apexbank.modules.idempotency.application.fingerprint.RequestFingerprint;
import com.apexbank.modules.statement.domain.StatementRequest;
import com.apexbank.modules.statement.domain.StatementRequest.Accepted;
import com.apexbank.modules.statement.domain.StatementRequest.Criteria;
import com.apexbank.modules.statement.domain.StatementRequest.Direction;
import com.apexbank.modules.statement.domain.StatementRequest.Filters;
import com.apexbank.modules.statement.domain.StatementRequest.Metadata;
import com.apexbank.modules.statement.domain.StatementRequest.Page;
import com.apexbank.modules.statement.domain.StatementRequest.Status;
import com.apexbank.modules.statement.infrastructure.StatementRequestStore;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.security.AuthenticatedIdentity;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
public class Statements {
    private final AccountAccess access;
    private final StatementRequestStore requests;
    private final BankConfigurationService configuration;
    private final IdempotencyService idempotency;
    private final AuditRecorder audit;
    private final JsonMapper json;
    private final Clock clock;

    @Transactional(timeout = 10)
    public Accepted create(AuthenticatedIdentity actor, String key, Criteria input) {
        UUID customer = access.lockCustomer(actor);
        Instant now = clock.instant().truncatedTo(ChronoUnit.MICROS);
        Criteria criteria = normalize(input, now);
        if (!requests.ownsSelection(customer, criteria.accountIds())) {
            throw new ApexBankException("STATEMENT_ACCOUNT_NOT_ALLOWED", HttpStatus.FORBIDDEN,
                    "One or more selected accounts are unavailable for statements.");
        }
        var fingerprint = RequestFingerprint.builder("statement.create")
                .text("accounts", criteria.accountIds().stream().map(UUID::toString).collect(Collectors.joining(",")))
                .text("format", criteria.format().name())
                .text("from", criteria.from().toString())
                .text("until", criteria.until().toString())
                .text("direction", criteria.direction().name()).build();
        var result = idempotency.executeWithSnapshot(Scope.authenticated(actor.userId(), "STATEMENT_CREATE"), key,
                fingerprint, Duration.ofHours(24), () -> insert(actor, customer, criteria, now));
        return json.readValue(result.payload(), Accepted.class);
    }

    private Snapshot insert(AuthenticatedIdentity actor, UUID customer, Criteria criteria, Instant now) {
        if (requests.pending(customer)) {
            throw new ApexBankException("STATEMENT_ALREADY_PENDING", HttpStatus.CONFLICT,
                    "A statement request is already scheduled or processing.");
        }
        requests.cooldown(customer, now).ifPresent(deadline -> {
            Duration remaining = Duration.between(now, deadline);
            long seconds = remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
            throw new ApexBankException("STATEMENT_REQUEST_LIMIT_REACHED", HttpStatus.TOO_MANY_REQUESTS,
                    "The statement request cooldown is still in effect.",
                    Map.of("nextAllowedAt", deadline, "retryAfterSeconds", seconds));
        });
        var policy = configuration.getStatementPolicy();
        UUID id = UUID.randomUUID();
        requests.insert(id, customer, criteria, now, StatementRequest.nextSlot(now, policy.generationHourIst()), policy);
        audit.recordActorEvent(actor.userId(), actor.role(), null, "STATEMENT_REQUESTED", "STATEMENT_REQUEST", id.toString());
        return new Snapshot(id, json.writeValueAsString(new Accepted(id, Status.REQUESTED, criteria.format(), now)));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Page list(AuthenticatedIdentity actor, Filters filters) {
        UUID customer = access.requireReadableCustomer(actor);
        if (filters.page() < 0 || filters.page() > 1000 || filters.pageSize() < 1 || filters.pageSize() > 100
                || filters.from() != null && filters.until() != null && !filters.from().isBefore(filters.until())) {
            throw invalidRequest();
        }
        return requests.list(customer, filters, clock.instant().truncatedTo(ChronoUnit.MICROS));
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ, timeout = 5)
    public Metadata detail(AuthenticatedIdentity actor, UUID id) {
        var customer = access.requireReadableCustomer(actor);
        return requests.find(customer, id, clock.instant().truncatedTo(ChronoUnit.MICROS)).orElseThrow(Statements::notFound);
    }

    private static Criteria normalize(Criteria input, Instant now) {
        if (input == null || input.accountIds() == null || input.accountIds().isEmpty()
                || input.accountIds().stream().anyMatch(Objects::isNull)
                || new HashSet<>(input.accountIds()).size() != input.accountIds().size()
                || input.format() == null || input.from() == null || input.until() == null
                || input.from().getYear() < 1 || !input.from().isBefore(input.until())
                || input.until().isAfter(now.atZone(StatementRequest.BUSINESS_ZONE).toLocalDate().plusDays(1))) {
            throw invalidRequest();
        }
        return new Criteria(input.accountIds().stream().sorted().toList(), input.format(), input.from(), input.until(),
                input.direction() == null ? Direction.ALL : input.direction());
    }

    public static ApexBankException invalidRequest() {
        return new ApexBankException("STATEMENT_INVALID_REQUEST", HttpStatus.BAD_REQUEST, "Provide valid statement criteria.");
    }

    public static ApexBankException notFound() {
        return new ApexBankException("STATEMENT_NOT_FOUND", HttpStatus.NOT_FOUND, "Statement request was not found.");
    }

    public static ApexBankException fileExpired() {
        return new ApexBankException("STATEMENT_FILE_EXPIRED", HttpStatus.GONE,
                "The statement file is no longer available.");
    }

    public static ApexBankException resendLimited(Instant next, Instant now) {
        Duration remaining = Duration.between(now, next);
        long seconds = remaining.getSeconds() + (remaining.getNano() == 0 ? 0 : 1);
        return new ApexBankException("STATEMENT_RESEND_LIMIT_REACHED", HttpStatus.TOO_MANY_REQUESTS,
                "Wait before requesting another statement resend.",
                Map.of("nextAllowedAt", next, "retryAfterSeconds", seconds));
    }

    public static ApexBankException resendWindowClosed() {
        return new ApexBankException("STATEMENT_RESEND_WINDOW_CLOSED", HttpStatus.UNPROCESSABLE_CONTENT,
                "The statement is too close to expiry to resend by email. You can still download it until it expires.");
    }

    public static ApexBankException unavailable() {
        return new ApexBankException("STATEMENT_SERVICE_UNAVAILABLE", HttpStatus.SERVICE_UNAVAILABLE,
                "Statement capability is temporarily unavailable.");
    }
}
