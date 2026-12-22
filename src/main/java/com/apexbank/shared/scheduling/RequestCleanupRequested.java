package com.apexbank.shared.scheduling;

import java.util.Objects;
import java.util.function.IntSupplier;

public record RequestCleanupRequested(IntSupplier remainingMillis) {
    public static final int MIN_REMAINING_MILLIS = 20_000;

    public RequestCleanupRequested {
        Objects.requireNonNull(remainingMillis);
    }
}
