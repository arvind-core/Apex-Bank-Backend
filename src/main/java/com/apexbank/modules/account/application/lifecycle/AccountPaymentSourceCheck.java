package com.apexbank.modules.account.application.lifecycle;

import java.util.UUID;

/** Published synchronously while the source account is locked. */
public record AccountPaymentSourceCheck(UUID accountId, Operation operation) {
    public enum Operation { SUSPENSION, CLOSURE }
}
