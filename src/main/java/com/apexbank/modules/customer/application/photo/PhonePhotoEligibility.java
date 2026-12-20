package com.apexbank.modules.customer.application.photo;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/** Revalidates the exact recipient mapping within the caller's PostgreSQL snapshot. */
public interface PhonePhotoEligibility {
    boolean isCurrent(UUID subject, Mapping mapping);

    record Mapping(UUID upi, UUID account, Instant mappedAt) {
        public Mapping {
            Objects.requireNonNull(upi);
            Objects.requireNonNull(account);
            Objects.requireNonNull(mappedAt);
        }
    }
}
