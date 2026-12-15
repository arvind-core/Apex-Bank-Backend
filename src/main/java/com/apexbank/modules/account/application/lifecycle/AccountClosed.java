package com.apexbank.modules.account.application.lifecycle;

import java.time.Instant;
import java.util.UUID;

/** Synchronous notification raised while the final account closure transaction holds the account lock. */
public record AccountClosed(UUID accountId, UUID branchId, Instant closedAt) {}
