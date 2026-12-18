package com.apexbank.modules.configuration.domain;

import java.time.Duration;

public record BranchTransferValidityPolicy(Integer validityDays) {
    public BranchTransferValidityPolicy {
        if (validityDays == null || validityDays < 1 || validityDays > 90) {
            throw new IllegalArgumentException("Branch transfer validity must be between 1 and 90 days");
        }
    }

    public Duration validity() {
        return Duration.ofDays(validityDays);
    }
}
