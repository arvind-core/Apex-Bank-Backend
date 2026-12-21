package com.apexbank.modules.statement.domain;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;

public final class StatementRequest {
    public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Kolkata");

    private StatementRequest() {}

    public enum Format { PDF, CSV }
    public enum Direction { ALL, INCOMING, OUTGOING }
    public enum Status { REQUESTED, PROCESSING, READY, FAILED }
    public enum Failure {
        STATEMENT_GENERATION_FAILED,
        STATEMENT_LIMIT_EXCEEDED
    }

    public record Criteria(List<UUID> accountIds, Format format, LocalDate from, LocalDate until, Direction direction) {}
    public record Accepted(UUID statementRequestId, Status status, Format format, Instant requestedAt) {}
    public record Metadata(UUID statementRequestId, Status status, Format format, Instant requestedAt,
                           Instant readyAt, Instant expiresAt, Failure failureCode) {}
    public record Page(List<Metadata> items, int page, int pageSize, long totalElements, long totalPages) {}
    public record Filters(Status status, Format format, Instant from, Instant until, int page, int pageSize, boolean oldestFirst) {}

    public static Instant nextSlot(Instant requestedAt, int hour) {
        var day = requestedAt.atZone(BUSINESS_ZONE).toLocalDate();
        var slot = day.atTime(hour, 0).atZone(BUSINESS_ZONE);
        return slot.toInstant().isBefore(requestedAt) ? slot.plusDays(1).toInstant() : slot.toInstant();
    }
}
