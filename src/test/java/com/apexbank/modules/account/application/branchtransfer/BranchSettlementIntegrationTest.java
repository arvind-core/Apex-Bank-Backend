package com.apexbank.modules.account.application.branchtransfer;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.domain.AccountType;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.finance.application.central.DepositRelocationPosting.Consolidated;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning;
import com.apexbank.modules.organization.application.decommission.BranchDecommissioning.Accepted;
import com.apexbank.shared.exception.ApexBankException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.account.opening-retention=PT1H", "apexbank.upi.bank-suffix=settlement.test"
})
@Import({TestcontainersConfiguration.class, BranchSettlementIntegrationTest.Time.class})
@ActiveProfiles("test")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BranchSettlementIntegrationTest extends DebitCardFixtures {
    @Autowired private BranchDecommissioning decommission;
    @Autowired private RelocateAccount relocation;
    @Autowired private MutableClock clock;

    @Test
    void reconcilesTwoDistinctEventsInOneTransactionAndMovesAllLiveBalances() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        var owner = actor(UserRole.CUSTOMER);
        UUID active = account(owner, AccountType.SAVINGS, source);
        UUID suspended = account(owner, AccountType.CURRENT, source);
        jdbc.sql("""
                UPDATE account SET status = 'SUSPENDED', suspended_until = updated_at + interval '10 days' WHERE id = :account
                """).param("account", suspended).update();
        UUID destinationAccount = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, destination);
        String activeState = snapshot(active);
        String suspendedState = snapshot(suspended);
        BigDecimal before = balance("CENTRAL_FUNDING");
        BigDecimal receivables = balance("LOAN_RECEIVABLES");
        BigDecimal capital = balance("SYSTEM_CAPITAL");

        var request = schedule(source, destination);
        var result = new TransactionTemplate(transactions).execute(tx -> move(request));
        assertThat(result.accountCount()).isEqualTo(2);
        assertThat(result.fundsEventId()).isNotNull().isNotEqualTo(result.depositsEventId());
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(before.add(new BigDecimal("5.00")));
        assertThat(balance("SYSTEM_CAPITAL")).isEqualByComparingTo(capital);
        assertThat(balance("LOAN_RECEIVABLES")).isEqualByComparingTo(receivables);
        assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("0.00");
        assertThat(balance("BRANCH_FUNDS:" + destination)).isEqualByComparingTo("5.00");
        assertThat(balance("CUSTOMER_DEPOSIT_BACKING:" + source)).isEqualByComparingTo("0.00");
        assertThat(balance("CUSTOMER_DEPOSIT_LIABILITY:" + source)).isEqualByComparingTo("0.00");
        assertThat(balance("CUSTOMER_DEPOSIT_BACKING:" + destination)).isEqualByComparingTo("60.00");
        assertThat(balance("CUSTOMER_DEPOSIT_LIABILITY:" + destination)).isEqualByComparingTo("60.00");
        assertThat(snapshot(active)).isEqualTo(activeState);
        assertThat(snapshot(suspended)).isEqualTo(suspendedState);
        assertThat(currentBranch(active)).isEqualTo(destination);
        assertThat(currentBranch(suspended)).isEqualTo(destination);
        assertThat(currentBranch(destinationAccount)).isEqualTo(destination);
        assertThat(jdbc.sql("""
                SELECT count(DISTINCT recording_transaction_id) FROM financial_transaction WHERE id IN (:funds, :deposits)
                """).param("funds", result.fundsEventId()).param("deposits", result.depositsEventId())
                .query(Integer.class).single()).isOne();
        assertThat(jdbc.sql("SELECT count(*) FROM ledger_entry WHERE financial_transaction_id = :id")
                .param("id", result.depositsEventId()).query(Integer.class).single()).isEqualTo(4);
        assertThat(jdbc.sql("SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = :id")
                .param("id", result.depositsEventId()).query(Integer.class).single()).isZero();
        assertThat(jdbc.sql("SELECT count(*) FROM account_opening_funding WHERE branch_id = :source")
                .param("source", source).query(Integer.class).single()).isEqualTo(2);
        assertThatThrownBy(() -> jdbc.sql("DELETE FROM branch_decommission_account WHERE operation_id = :id")
                .param("id", request.operationId()).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void zeroDepositPhaseMovesAZeroBalanceAccountWithoutJournalLines() {
        UUID destination = createBranchFor(branchManager);
        UUID source = createBranchFor(branchManager);
        UUID account = zeroAccount(source);
        var request = schedule(source, destination);
        var result = new TransactionTemplate(transactions).execute(tx -> move(request));
        assertThat(result.accountCount()).isOne();
        assertThat(result.fundsEventId()).isNotNull();
        assertThat(result.depositsEventId()).isNull();
        assertThat(currentBranch(account)).isEqualTo(destination);
        assertThat(jdbc.sql("""
                SELECT balance FROM branch_decommission_account WHERE operation_id = :id AND account_id = :account
                """).param("id", request.operationId()).param("account", account).query(BigDecimal.class).single())
                .isEqualByComparingTo("0.00");
    }

    @Test
    void rollbackAfterAccountMovesRestoresBothPostingsAndTheRoute() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, source);
        BigDecimal central = balance("CENTRAL_FUNDING");
        var request = schedule(source, destination);
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            var moved = move(request);
            assertThat(moved.depositsEventId()).isNotNull();
            throw new IllegalStateException("Injected failure after account movement");
        })).isInstanceOf(IllegalStateException.class).hasMessageContaining("Injected failure");
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central);
        assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("5");
        assertThat(balance("CUSTOMER_DEPOSIT_BACKING:" + source)).isEqualByComparingTo("20");
        assertThat(currentBranch(account)).isEqualTo(source);
        assertThat(decommission.status(admin, source, request.operationId()).status()).isEqualTo("SCHEDULED");
        assertThat(new TransactionTemplate(transactions).execute(tx -> move(request)).depositsEventId()).isNotNull();
        assertThat(currentBranch(account)).isEqualTo(destination);
    }

    @Test
    void depositPostingFailureRollsBackAnEarlierFundsReturn() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, source);
        BigDecimal central = balance("CENTRAL_FUNDING");
        var request = schedule(source, destination);
        jdbc.sql("""
                CREATE FUNCTION fail_consolidation_deposits() RETURNS TRIGGER LANGUAGE plpgsql AS $$
                BEGIN
                    IF NOT EXISTS (SELECT FROM financial_transaction WHERE transaction_type = 'BRANCH_FUNDS_RETURN'
                            AND recording_transaction_id = pg_current_xact_id()) THEN
                        RAISE EXCEPTION 'Funds return must precede the deposits';
                    END IF;
                    RAISE EXCEPTION 'Injected deposit posting failure' USING ERRCODE = '23514';
                END;
                $$;
                CREATE TRIGGER fail_consolidation_deposits BEFORE INSERT ON financial_transaction
                    FOR EACH ROW WHEN (NEW.transaction_type = 'BRANCH_DEPOSIT_CONSOLIDATION')
                    EXECUTE FUNCTION fail_consolidation_deposits();
                """).update();
        try {
            assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(tx -> move(request)))
                    .hasStackTraceContaining("Injected deposit posting failure");
            assertThat(currentBranch(account)).isEqualTo(source);
            assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central);
            assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("5");
            assertThat(balance("CUSTOMER_DEPOSIT_BACKING:" + source)).isEqualByComparingTo("20");
        } finally {
            jdbc.sql("DROP TRIGGER fail_consolidation_deposits ON financial_transaction").update();
            jdbc.sql("DROP FUNCTION fail_consolidation_deposits()").update();
        }
    }

    @Test
    void unavailableBackingAbortsTheEntireSettlement() {
        UUID source = createBranchFor(branchManager);
        UUID destination = createBranchFor(branchManager);
        UUID account = account(actor(UserRole.CUSTOMER), AccountType.SAVINGS, source);
        var request = schedule(source, destination);
        jdbc.sql("UPDATE ledger_account SET status = 'INACTIVE' WHERE account_code = :code")
                .param("code", "CUSTOMER_DEPOSIT_BACKING:" + source).update();
        BigDecimal central = balance("CENTRAL_FUNDING");
        assertThatThrownBy(() -> new TransactionTemplate(transactions).execute(tx -> move(request)))
                .isInstanceOf(ApexBankException.class);
        assertThat(currentBranch(account)).isEqualTo(source);
        assertThat(balance("CENTRAL_FUNDING")).isEqualByComparingTo(central);
        assertThat(balance("BRANCH_FUNDS:" + source)).isEqualByComparingTo("5");
        assertThat(decommission.status(admin, source, request.operationId()).attempts()).isZero();
    }

    private Accepted schedule(UUID source, UUID destination) {
        return decommission.schedule(admin, source, destination, "Simulated consolidation", key());
    }

    private Consolidated move(Accepted request) {
        clock.now = request.scheduledAt();
        jdbc.sql("SELECT id FROM branch WHERE id IN (:branches) ORDER BY id FOR NO KEY UPDATE")
                .param("branches", List.of(request.sourceBranchId(), request.destinationBranchId())).query(UUID.class).list();
        jdbc.sql("""
                UPDATE branch_decommission SET status = 'PROCESSING', updated_at = scheduled_at, attempts = attempts + 1
                WHERE id = :id
                """).param("id", request.operationId()).update();
        var cohort = relocation.lockLiveAccounts(request.sourceBranchId());
        return relocation.consolidate(request.operationId(), cohort, name(request.sourceBranchId()),
                request.destinationBranchId(), name(request.destinationBranchId()));
    }

    private BigDecimal balance(String code) {
        return jdbc.sql("SELECT balance FROM ledger_account WHERE account_code = :code")
                .param("code", code).query(BigDecimal.class).single();
    }

    private String snapshot(UUID account) {
        return jdbc.sql("""
                SELECT (to_jsonb(a) - ARRAY['branch_id', 'branch_routing_revision'])::text FROM account a WHERE id = :id
                """).param("id", account).query(String.class).single();
    }

    private UUID currentBranch(UUID account) {
        return jdbc.sql("SELECT branch_id FROM account WHERE id = :id").param("id", account).query(UUID.class).single();
    }

    private String name(UUID branch) {
        return jdbc.sql("SELECT name FROM branch WHERE id = :id").param("id", branch).query(String.class).single();
    }

    private UUID zeroAccount(UUID source) {
        var owner = actor(UserRole.CUSTOMER);
        return jdbc.sql("""
                INSERT INTO account (id, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
                SELECT gen_random_uuid(), id, :source, 'SAVINGS', 0, 'ACTIVE', now(), now()
                FROM customer WHERE user_account_id = :owner RETURNING id
                """).param("source", source).param("owner", owner.userId()).query(UUID.class).single();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean @Primary MutableClock settlementClock() { return new MutableClock(); }
    }

    static class MutableClock extends Clock {
        private Instant now = Instant.parse("2028-01-01T20:00:00Z");
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        @Override public Instant instant() { return now; }
    }
}
