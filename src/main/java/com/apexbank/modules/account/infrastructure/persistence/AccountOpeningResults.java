package com.apexbank.modules.account.infrastructure.persistence;

import com.apexbank.modules.account.application.opening.CreatedAccount;
import com.apexbank.modules.account.domain.AccountType;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class AccountOpeningResults {
    private final JdbcClient jdbc;

    public void storePrimarySnapshot(UUID eventId, boolean primary) {
        jdbc.sql("""
                INSERT INTO account_opening_result (financial_transaction_id, primary_for_default_phone_upi)
                VALUES (:event, :primary)
                """).param("event", eventId).param("primary", primary).update();
    }

    public Optional<Result> find(UUID eventId, UUID customerId) {
        return jdbc.sql("""
                SELECT f.status, a.id AS account_id, a.account_number, a.account_type,
                    b.id AS branch_id, b.branch_code, b.ifsc, party.display_snapshot AS branch_name,
                    effect.resulting_balance, r.primary_for_default_phone_upi
                FROM account_opening_funding funding
                JOIN financial_transaction f ON f.id = funding.financial_transaction_id
                LEFT JOIN account_opening_result r ON r.financial_transaction_id = f.id
                LEFT JOIN account a ON a.id = funding.account_id AND a.customer_id = funding.customer_id
                LEFT JOIN branch b ON b.id = funding.branch_id
                LEFT JOIN transaction_party party ON party.financial_transaction_id = f.id
                    AND party.party_type = 'BRANCH' AND party.party_reference = b.id::text
                LEFT JOIN transaction_account_effect effect ON effect.financial_transaction_id = f.id
                    AND effect.account_id = a.id
                WHERE funding.financial_transaction_id = :event AND funding.customer_id = :customer
                    AND f.transaction_type = 'ACCOUNT_INITIAL_FUNDING'
                    AND ((f.status = 'FAILED' AND f.failure_reason = 'INSUFFICIENT_CENTRAL_LEDGER_FUNDS')
                        OR (f.status = 'SUCCESS' AND r.financial_transaction_id IS NOT NULL
                            AND a.id IS NOT NULL AND party.id IS NOT NULL AND effect.id IS NOT NULL))
                """).param("event", eventId).param("customer", customerId).<Result>query((row, index) -> {
                    if ("FAILED".equals(row.getString("status"))) {
                        return new InsufficientFunds();
                    }
                    return new Success(new CreatedAccount(row.getObject("account_id", UUID.class),
                            row.getString("account_number"), AccountType.valueOf(row.getString("account_type")),
                            "ACTIVE", new CreatedAccount.Branch(row.getObject("branch_id", UUID.class),
                            row.getString("branch_code"), row.getString("ifsc"), row.getString("branch_name")),
                            row.getBigDecimal("resulting_balance"), row.getBoolean("primary_for_default_phone_upi")));
                }).optional();
    }

    public sealed interface Result permits Success, InsufficientFunds {}

    public record Success(CreatedAccount account) implements Result {}

    public record InsufficientFunds() implements Result {}
}
