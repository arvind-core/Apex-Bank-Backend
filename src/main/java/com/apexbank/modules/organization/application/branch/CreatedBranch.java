package com.apexbank.modules.organization.application.branch;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

public record CreatedBranch(UUID branchId, String branchCode, String ifsc, String name, Location location, UUID managerId,
                            String status, BigDecimal initialBranchFunds, BigDecimal customerDepositPosition,
                            String fundingTransactionReference, Instant createdAt) {
    public record Location(String address) {
    }
}
