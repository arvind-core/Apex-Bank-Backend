package com.apexbank.modules.account.application.scheduled;

import java.util.function.IntSupplier;

/** An internal request to recover already accepted loan offers. */
public record LoanOriginationRecoveryRequested(IntSupplier remainingMillis) {
    public static final String WORKER_PROFILE = "((local | test) & !prod) | (prod & !local & !test)";
}
