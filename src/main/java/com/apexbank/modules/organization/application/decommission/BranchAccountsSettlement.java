package com.apexbank.modules.organization.application.decommission;

import java.util.UUID;

/** Account-side settlement used while the two branches are locked by the decommission transaction. */
public interface BranchAccountsSettlement {
    LockedAccounts lockForConsolidation(UUID source);

    interface LockedAccounts {
        Posted settle(UUID operation, String sourceName, UUID destination, String destinationName);
    }

    record Posted(UUID fundsEventId, UUID depositsEventId) {}
}
