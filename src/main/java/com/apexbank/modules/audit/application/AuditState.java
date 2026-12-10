package com.apexbank.modules.audit.application;

import com.apexbank.modules.audit.domain.AuditStatePolicy;
import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import com.apexbank.shared.money.Money;

public final class AuditState {

    private final Map<String, String> values;

    private AuditState(Map<String, String> values) {
        this.values = AuditStatePolicy.validateAndCopy(values);
    }

    public static AuditState status(String status) {
        if (status == null) {
            throw new IllegalArgumentException(
                    "status must not be null"
            );
        }

        return new AuditState(Map.of("status", status));
    }

    public static AuditState centralLedgerBalance(BigDecimal balance) {
        if (balance == null || balance.scale() != 2 || balance.signum() < 0 || balance.precision() > 19) {
            throw new IllegalArgumentException("Invalid Central Ledger audit balance");
        }
        return new AuditState(Map.of("centralLedgerBalance", balance.toPlainString()));
    }

    public static AuditState branchCreated(UUID managerId, UUID assignmentId, String transactionReference,
                                          Money initialFunding, Money centralBalance) {
        return new AuditState(Map.of("managerId", managerId.toString(), "assignmentId", assignmentId.toString(),
                "transactionReference", transactionReference, "initialBranchFunding",
                Money.positive(initialFunding.value()).value().toPlainString(),
                "centralLedgerBalance", Money.nonnegative(centralBalance.value()).value().toPlainString()));
    }

    Map<String, String> asMap() {
        return values;
    }
}
