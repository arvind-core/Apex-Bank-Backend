package com.apexbank.modules.account.application.query;

import com.apexbank.modules.account.domain.Account.Status;
import com.apexbank.modules.account.domain.AccountType;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public final class AccountViews {
    private AccountViews() {}

    public record Recipient(String accountNumber, String ifsc, String accountHolderName) {}

    public record Branch(UUID branchId, String branchCode, String ifsc, String name) {}

    public record Summary(UUID accountId, String accountNumber, AccountType accountType, Status status,
                          Branch branch, BigDecimal balance, boolean isPrimaryForDefaultPhoneUpi) {}

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Details(UUID accountId, String accountNumber, AccountType accountType, Status status,
                          Branch branch, BigDecimal balance, boolean isPrimaryForDefaultPhoneUpi,
                          Instant createdAt, Instant updatedAt, Instant suspendedUntil, Instant closureCoolingEndsAt,
                          Instant closedAt) {}

    public record Page(List<Summary> items, int page, int pageSize, long totalElements, long totalPages) {}
}
