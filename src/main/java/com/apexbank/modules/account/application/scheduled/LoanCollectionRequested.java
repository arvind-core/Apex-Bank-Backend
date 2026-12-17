package com.apexbank.modules.account.application.scheduled;

import java.util.function.IntSupplier;

public record LoanCollectionRequested(IntSupplier remainingMillis) {}
