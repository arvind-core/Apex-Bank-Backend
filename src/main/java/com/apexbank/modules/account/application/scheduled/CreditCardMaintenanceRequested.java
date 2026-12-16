package com.apexbank.modules.account.application.scheduled;

import java.util.function.IntSupplier;

/** Internal task trigger from the scheduled-jobs Lambda or local scheduler. */
public record CreditCardMaintenanceRequested(IntSupplier remainingMillis) {}
