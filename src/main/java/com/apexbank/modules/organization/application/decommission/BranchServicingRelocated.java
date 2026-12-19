package com.apexbank.modules.organization.application.decommission;

import java.util.List;
import java.util.UUID;

/** Published synchronously while the consolidation and its servicing rows are locked. */
public record BranchServicingRelocated(UUID operationId, UUID sourceBranchId, UUID destinationBranchId,
                                       List<UUID> loans, List<UUID> loanReviews, List<UUID> cards,
                                       List<UUID> cardReviews, List<UUID> creditLimitReviews) {}
