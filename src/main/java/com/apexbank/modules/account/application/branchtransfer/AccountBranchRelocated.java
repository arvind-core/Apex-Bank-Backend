package com.apexbank.modules.account.application.branchtransfer;

import java.time.Instant;
import java.util.UUID;

/** Delivered synchronously in the account relocation transaction. */
public record AccountBranchRelocated(UUID relocationId, UUID customerId, UUID accountId, UUID sourceBranchId,
                                     UUID destinationBranchId, boolean lastEligibleSourceAccount, Instant at) {}
