package com.apexbank.shared.scheduling;

import java.util.function.IntSupplier;

public record StatementJobRequested(Kind kind, IntSupplier remainingMillis) {
    public enum Kind { GENERATION, MAINTENANCE }
}
