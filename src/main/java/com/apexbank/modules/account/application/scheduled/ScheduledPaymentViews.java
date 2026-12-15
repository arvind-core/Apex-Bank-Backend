package com.apexbank.modules.account.application.scheduled;

import com.apexbank.modules.account.domain.ScheduledPayment.Status;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class ScheduledPaymentViews {
    private ScheduledPaymentViews() {}

    public record View(UUID id, Status status, UUID sourceAccountId, String sourceUpiId, String receiverUpiId,
                       UUID receiverAccountId, BigDecimal amount, String remark, Instant scheduledAt,
                       Instant executionDeadline, Instant createdAt) {}

    public record Page(List<View> items, int page, int pageSize, long totalElements, long totalPages) {}
}
