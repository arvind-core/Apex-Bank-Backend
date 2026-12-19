package com.apexbank.modules.audit.application;

import com.apexbank.modules.audit.domain.AuditStatePolicy;
import java.math.BigDecimal;
import java.time.Instant;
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

    public static AuditState loanMandate(UUID accountId, long revision) {
        return new AuditState(Map.of("accountId", accountId.toString(), "destinationRevision", Long.toString(revision)));
    }

    public static AuditState loanOffer(UUID customerId, UUID offerId, BigDecimal amount, Instant validTill) {
        return new AuditState(Map.of("customerId", customerId.toString(), "offerId", offerId.toString(),
                "approvedAmount", Money.positive(amount).value().toPlainString(), "validTill", validTill.toString(),
                "status", "OFFER_PENDING"));
    }

    public static AuditState loanProduct(long version, boolean active) {
        return new AuditState(Map.of("version", Long.toString(version), "status", active ? "ACTIVE" : "INACTIVE"));
    }

    public static AuditState centralLedgerBalance(BigDecimal balance) {
        if (balance == null || balance.scale() != 2 || balance.signum() < 0 || balance.precision() > 19) {
            throw new IllegalArgumentException("Invalid Central Ledger audit balance");
        }
        return new AuditState(Map.of("centralLedgerBalance", balance.toPlainString()));
    }

    public static AuditState branchFundingApproval(String reference, Money approvedAmount) {
        return new AuditState(Map.of("status", "APPROVED", "transactionReference", reference,
                "approvedAmount", Money.positive(approvedAmount.value()).value().toPlainString()));
    }

    public static AuditState branchCreated(UUID managerId, UUID assignmentId, String transactionReference,
                                          Money initialFunding, Money centralBalance) {
        return new AuditState(Map.of("managerId", managerId.toString(), "assignmentId", assignmentId.toString(),
                "transactionReference", transactionReference, "initialBranchFunding",
                Money.positive(initialFunding.value()).value().toPlainString(),
                "centralLedgerBalance", Money.nonnegative(centralBalance.value()).value().toPlainString()));
    }

    public static AuditState defaultUpiDestination(UUID accountId) {
        return new AuditState(Map.of("accountId", accountId.toString()));
    }

    public static AuditState debitCardControls(boolean online, boolean international) {
        return new AuditState(Map.of("onlineEnabled", Boolean.toString(online),
                "internationalEnabled", Boolean.toString(international)));
    }

    public static AuditState debitCardLimit(UUID cardId, String type, String status, Money amount) {
        return new AuditState(Map.of("cardId", cardId.toString(), "limitType", type,
                "status", status, "limitAmount", amount.value().toPlainString()));
    }

    public static AuditState accountClosureRequest(UUID accountId, String status) {
        return new AuditState(Map.of("accountId", accountId.toString(), "status", status));
    }

    public static AuditState branchTransferSlot(Instant opening) {
        return new AuditState(Map.of("scheduledAt", opening.toString()));
    }

    public static AuditState scheduledPayment(UUID customerId, UUID accountId, String status, String reference) {
        return new AuditState(reference == null
                ? Map.of("customerId", customerId.toString(), "accountId", accountId.toString(), "status", status)
                : Map.of("customerId", customerId.toString(), "accountId", accountId.toString(), "status", status,
                        "transactionReference", reference));
    }

    public static AuditState accountOpened(String transactionReference, String accountType, Money amount, boolean primary) {
        return new AuditState(Map.of("transactionReference", transactionReference, "accountType", accountType,
                "initialAccountFunding", Money.positive(amount.value()).value().toPlainString(),
                "defaultPhoneUpiActivated", Boolean.toString(primary)));
    }

    public static AuditState branchManagerAssignment(UUID managerId, UUID assignmentId) {
        return new AuditState(Map.of("managerId", managerId.toString(), "assignmentId", assignmentId.toString()));
    }

    public static AuditState branchOperationalDetails(String name, String address) {
        return new AuditState(Map.of("branchName", name, "branchAddress", address));
    }

    public static AuditState managerDeactivationSchedule(UUID scheduleId, Instant deadline) {
        return new AuditState(Map.of("status", "DEACTIVATION_SCHEDULED", "scheduleId", scheduleId.toString(),
                "deactivationDeadline", deadline.toString()));
    }

    public static AuditState managerDeactivated(String accountStatus) {
        return new AuditState(Map.of("status", "INACTIVE", "accountStatus", accountStatus));
    }

    Map<String, String> asMap() {
        return values;
    }
}
