package com.apexbank.modules.organization.application.query;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class ManagerCustomerViews {
    private ManagerCustomerViews() {}

    public record Customer(UUID customerId, String displayName, String userId, long accountCount,
                           long activeAccountCount, String status) {}

    public record Account(UUID accountId, String accountType, String status, String maskedAccountNumber) {}

    public record Accounts(List<Account> accounts) {}

    public record Detail(Customer customer, List<Account> accounts, List<PendingReference> pendingRequests) {}

    public record PendingReference(String type, UUID requestId, String status, String detailPath) {}

    public record Activity(UUID activityId, String transactionReference, String activityType, UUID customerId,
                           UUID accountId, String maskedAccountNumber, String direction, BigDecimal amount,
                           Instant transactionAt) {}
}
