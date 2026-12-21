package com.apexbank.shared.scheduling;

import java.util.Objects;
import java.util.function.IntSupplier;

public record AuthenticationCleanupRequested(IntSupplier remainingMillis) {
    public static final int MIN_REMAINING_MILLIS = 15_000;

    public AuthenticationCleanupRequested {
        Objects.requireNonNull(remainingMillis);
    }
}
