package com.apexbank.modules.configuration.domain;

import java.time.Duration;

public record ProfileChangeValidityPolicy(Integer validityDays) {
    public ProfileChangeValidityPolicy {
        if (validityDays == null || validityDays < 1 || validityDays > 90) {
            throw new IllegalArgumentException("Profile change validity must be between 1 and 90 days.");
        }
    }

    public Duration validity() {
        return Duration.ofDays(validityDays);
    }
}
