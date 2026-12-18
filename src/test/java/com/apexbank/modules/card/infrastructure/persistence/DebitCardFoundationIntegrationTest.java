package com.apexbank.modules.card.infrastructure.persistence;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.domain.DebitCard;
import com.apexbank.modules.card.domain.Limits;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.DebitCardPolicy;
import com.apexbank.modules.configuration.domain.DebitCardPolicy.LimitRange;
import com.apexbank.modules.finance.domain.ledger.CentralLedgerMovement;
import com.apexbank.modules.finance.domain.ledger.EntrySide;
import com.apexbank.modules.finance.domain.ledger.LedgerAccount;
import com.apexbank.modules.finance.domain.ledger.LedgerEntry;
import com.apexbank.modules.finance.domain.transaction.FinancialTransaction;
import com.apexbank.modules.finance.domain.transaction.TransactionParty;
import com.apexbank.modules.organization.application.configuration.ManageDebitCardConfiguration;
import com.apexbank.shared.exception.ApexBankException;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.account.opening-retention=PT1H",
        "apexbank.upi.bank-suffix=debit-cards.test"
})
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DebitCardFoundationIntegrationTest extends DebitCardFixtures {

    @Autowired private DebitCardRepository cards;
    @Autowired private DataSource dataSource;
    @Autowired private BankConfigurationService policyReader;
    @Autowired private ManageDebitCardConfiguration adminSettings;
    @Autowired private EntityManager entities;
    private final SecureRandom random = new SecureRandom();

    @Test
    void upgradesV44ToV51WithoutChangingExistingFinancialHistoryOrInventingPolicy() {
        String schema = "debit_upgrade_" + key().replace("-", "");
        var configuration = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            configuration.target("44").load().migrate();
            jdbc.sql("INSERT INTO " + schema + ".bank_configuration " + """
                    (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at)
                    VALUES (1, 6, 300, 5, 120, 30, now(), now())
                    """).update();
            var existing = seedCapitalInjection(schema);
            var previousEntries = journal(schema, existing);
            var upgraded = configuration.target("45").load();
            assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(1);
            upgraded.validate();
            assertThat(jdbc.sql("SELECT debit_card_policy IS NULL AND configuration_version = 0 AND otp_length = 6 "
                    + "FROM " + schema + ".bank_configuration").query(Boolean.class).single()).isTrue();
            var complete = configuration.target("51").load();
            assertThat(complete.migrate().migrationsExecuted).isEqualTo(6);
            complete.validate();
            assertThat(complete.info().current().getVersion().getVersion()).isEqualTo("51");
            assertThat(journal(schema, existing)).isEqualTo(previousEntries);
            assertThat(jdbc.sql("SELECT amount FROM " + schema + ".financial_transaction WHERE id = :id")
                    .param("id", existing).query(BigDecimal.class).single()).isEqualByComparingTo("123.45");
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    @Test
    void upgradesV48ThroughV51WithoutChangingExistingCardsAndPolicy() {
        String schema = "servicing_upgrade_" + key().replace("-", "");
        var configuration = Flyway.configure().dataSource(dataSource).schemas(schema).defaultSchema(schema);
        try {
            configuration.target("47").load().migrate();
            jdbc.sql("INSERT INTO " + schema + ".bank_configuration " + """
                    (id, otp_length, otp_validity_seconds, otp_max_attempts, otp_consumption_seconds,
                     otp_resend_cooldown_seconds, created_at, updated_at, debit_card_policy, configuration_version)
                    VALUES (1, 6, 300, 5, 120, 30, now(), now(), CAST(:policy AS jsonb), 4)
                    """).param("policy", """
                    {"savingsEligible":true,"currentEligible":false,"expiryDays":365,
                     "domesticTransaction":{"minimum":0,"defaultAmount":25,"maximum":100},
                     "domesticMonthly":{"minimum":0,"defaultAmount":50,"maximum":100},
                     "internationalTransaction":{"minimum":0,"defaultAmount":10,"maximum":100},
                     "internationalMonthly":{"minimum":0,"defaultAmount":20,"maximum":100},
                     "activationVerification":"SESSION","pinLength":4,"maxPinAttempts":3,"pinBlockSeconds":60}
                    """).update();
            var upgraded = configuration.target("48").load();
            assertThat(upgraded.migrate().migrationsExecuted).isEqualTo(1);
            upgraded.validate();
            UUID existing = seedV48Card(schema);
            var complete = configuration.target("51").load();
            assertThat(complete.migrate().migrationsExecuted).isEqualTo(3);
            complete.validate();
            assertThat(jdbc.sql("SELECT count(*) FROM " + schema + ".card_limit_request").query(Long.class).single())
                    .isZero();
            assertThat(jdbc.sql("SELECT otp_length = 6 AND configuration_version = 4 "
                    + "AND debit_card_policy->>'activationVerification' = 'SESSION' FROM " + schema + ".bank_configuration")
                    .query(Boolean.class).single()).isTrue();
            assertThat(jdbc.sql("""
                    SELECT last_four = '4412' AND status = 'ISSUED' AND domestic_transaction_limit = 5.25
                        AND expires_at - created_at = interval '14 days' AND replaces_card_id IS NULL
                        AND encode(number_fingerprint, 'hex') = repeat('bb', 32)
                    FROM %s.debit_card WHERE id = :id
                    """.formatted(schema)).param("id", existing).query(Boolean.class).single()).isTrue();
        } finally {
            jdbc.sql("DROP SCHEMA IF EXISTS " + schema + " CASCADE").update();
        }
    }

    private UUID seedCapitalInjection(String schema) {
        return new TransactionTemplate(transactions).execute(tx -> {
            jdbc.sql("SET LOCAL search_path TO " + schema).update();
            Instant time = Instant.now().truncatedTo(ChronoUnit.MICROS);
            Money amount = new Money(new BigDecimal("123.45"));
            UUID id = UUID.randomUUID();
            var event = new FinancialTransaction(id, "FT-" + id, FinancialTransaction.Type.CENTRAL_FUND_INJECTION,
                    FinancialTransaction.Status.SUCCESS, amount, time, time, "Upgrade fixture", null);
            entities.persist(event);
            entities.flush();
            entities.persist(new TransactionParty(event, TransactionParty.Type.CENTRAL_LEDGER,
                    LedgerAccount.CENTRAL_FUNDING, "Central Ledger"));
            for (String code : List.of(LedgerAccount.CENTRAL_FUNDING, LedgerAccount.SYSTEM_CAPITAL)) {
                UUID ledgerId = jdbc.sql("SELECT id FROM ledger_account WHERE account_code = :code")
                        .param("code", code).query(UUID.class).single();
                var side = code.equals(LedgerAccount.CENTRAL_FUNDING) ? EntrySide.DEBIT : EntrySide.CREDIT;
                entities.find(LedgerAccount.class, ledgerId).applyPosting(side, amount, time);
                entities.persist(new LedgerEntry(id, ledgerId, side, amount, time));
            }
            entities.persist(new CentralLedgerMovement(id, Money.ZERO, amount));
            return id;
        });
    }

    private List<String> journal(String schema, UUID id) {
        return jdbc.sql("""
                SELECT account_code || ':' || entry_type || ':' || amount FROM %s.ledger_entry e
                    JOIN %s.ledger_account a ON e.ledger_account_id = a.id
                WHERE financial_transaction_id = :id ORDER BY account_code
                """.formatted(schema, schema)).param("id", id).query(String.class).list();
    }

    private UUID seedV48Card(String schema) {
        return new TransactionTemplate(transactions).execute(tx -> {
            jdbc.sql("SET LOCAL search_path TO " + schema).update();
            var owner = actor(UserRole.CUSTOMER);
            UUID branchId = UUID.randomUUID();
            UUID fundingId = UUID.randomUUID();
            jdbc.sql("""
                    INSERT INTO branch (id, branch_code, name, address, status, created_at, updated_at)
                    VALUES (:branch, 'UPGRADE-CARD', 'Previous Card Branch', 'Fixture Road', 'INACTIVE', now(), now())
                    """).param("branch", branchId).update();
            jdbc.sql("""
                    INSERT INTO ledger_account (id, branch_id, account_code, account_name, account_type,
                        status, balance, created_at, updated_at)
                    VALUES (:funding, :branch, :code, 'Branch Funds', 'ASSET', 'ACTIVE', 0, now(), now())
                    """).param("funding", fundingId).param("branch", branchId).param("code", "BRANCH_FUNDS:" + branchId).update();
            jdbc.sql("""
                    INSERT INTO branch_financial_position
                        (branch_id, funding_account_id, customer_deposit_position, created_at, updated_at)
                    VALUES (:branch, :funding, 0, now(), now())
                    """).param("branch", branchId).param("funding", fundingId).update();
            UUID accountId = jdbc.sql("""
                    INSERT INTO account (id, customer_id, branch_id, account_type, balance, status, created_at, updated_at)
                    SELECT gen_random_uuid(), id, :branch, 'SAVINGS', 0, 'ACTIVE', now(), now()
                    FROM customer WHERE user_account_id = :owner RETURNING id
                    """).param("branch", branchId).param("owner", owner.userId()).query(UUID.class).single();
            return jdbc.sql("""
                    INSERT INTO debit_card (id, account_id, number_ciphertext, number_fingerprint, last_four, expires_at,
                        status, domestic_transaction_limit, domestic_monthly_limit, international_transaction_limit,
                        international_monthly_limit, created_at, updated_at)
                    VALUES (gen_random_uuid(), :account, decode(repeat('aa', 45), 'hex'), decode(repeat('bb', 32), 'hex'),
                        '4412', now() + interval '14 days', 'ISSUED', 5.25, 10, 3, 6, now(), now()) RETURNING id
                    """).param("account", accountId).query(UUID.class).single();
        });
    }

    @Test
    void preservesHistoryAndRejectsDuplicateCurrentCardsAndAccountReassignment() {
        UUID account = account();
        UUID differentAccount = account();
        var card = persistCard(account);
        assertThat(card.getStatus()).isEqualTo(DebitCard.Status.ISSUED);
        assertThat(card.isOnlineEnabled()).isFalse();
        assertThat(card.isInternationalEnabled()).isFalse();
        UUID cardId = card.getId();
        assertThatThrownBy(() -> persistCard(account)).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE debit_card SET account_id = :other WHERE id = :id")
                .param("other", differentAccount).param("id", cardId).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        for (var terminal : List.of("REPLACED", "EXPIRED", "CLOSED", "PERMANENTLY_UNUSABLE")) {
            jdbc.sql("UPDATE debit_card SET status = :status WHERE id = :id")
                    .param("status", terminal).param("id", card.getId()).update();
            UUID oldId = card.getId();
            assertThatThrownBy(() -> jdbc.sql("UPDATE debit_card SET status = 'ISSUED' WHERE id = :id")
                    .param("id", oldId).update()).isInstanceOf(DataIntegrityViolationException.class);
            card = persistCard(account);
        }
        assertThat(jdbc.sql("SELECT count(*) FROM debit_card WHERE account_id = :account")
                .param("account", account).query(Long.class).single()).isEqualTo(5);
    }

    @Test
    void databaseRejectsMismatchedCredentialsFingerprintReuseAndInvalidLimits() {
        UUID account = account();
        var card = persistCard(account);
        var second = persistCard(account());
        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE debit_card SET number_fingerprint = (SELECT number_fingerprint FROM debit_card WHERE id = :first)
                  WHERE id = :second
                """).param("first", card.getId()).param("second", second.getId()).update())
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE debit_card SET pin_hash = 'plaintext' WHERE id = :id")
                .param("id", card.getId()).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE debit_card SET domestic_transaction_limit = 1.001 WHERE id = :id")
                .param("id", card.getId()).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE debit_card SET online_enabled = NULL WHERE id = :id")
                .param("id", card.getId()).update()).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.sql("UPDATE debit_card SET status = 'ACTIVE' WHERE id = :id")
                .param("id", card.getId()).update()).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void concurrentPersistenceCreatesExactlyOneCurrentCard() throws Exception {
        UUID account = account();
        var start = new CountDownLatch(1);
        try (var executor = Executors.newFixedThreadPool(2)) {
            var first = executor.submit(() -> tryPersist(account, start));
            var second = executor.submit(() -> tryPersist(account, start));
            start.countDown();
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
    }

    @Test
    void adminPolicyIsValidatedVersionedAndAuditedWithoutRetrofittingExistingCards() {
        var card = persistCard(account());
        var policy = policy(365, "25.00");
        String key = DebitCardConfiguration.KEY;
        long initialVersion = adminSettings.current(admin, key).version();
        assertThatThrownBy(policyReader::getDebitCardPolicy).isInstanceOf(ApexBankException.class);
        assertThatThrownBy(() -> adminSettings.update(actor(UserRole.CUSTOMER), key, policy, initialVersion, "Denied"))
                .isInstanceOfSatisfying(ApexBankException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("ACCESS_DENIED"));
        assertThatThrownBy(() -> new LimitRange(BigDecimal.TEN, BigDecimal.ONE, new BigDecimal("30")))
                .isInstanceOf(IllegalArgumentException.class);
        var initial = adminSettings.update(admin, key, policy, initialVersion, "Initial debit policy");
        assertThat(initial.version()).isEqualTo(initialVersion + 1);
        assertThat(policyReader.getDebitCardPolicy()).isEqualTo(policy);
        assertThatThrownBy(() -> adminSettings.update(admin, key, policy, initialVersion, "Stale"))
                .isInstanceOfSatisfying(ApexBankException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("CONFIGURATION_VERSION_CONFLICT"));
        var changed = policy(180, "10.00");
        assertThat(adminSettings.update(admin, key, changed, initial.version(), "Lower limits for issuance").version())
                .isEqualTo(initial.version() + 1);
        assertThat(policyReader.getDebitCardPolicy()).isEqualTo(changed);
        var history = adminSettings.history(admin, key, null, admin.userId(), null, null, null, null);
        assertThat(history).hasSize(2);
        assertThat(history.getFirst().previousValue()).isEqualTo(policy);
        assertThat(history.getFirst().value()).isEqualTo(changed);
        assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE action = 'BANK_CONFIGURATION_UPDATED'")
                .query(Long.class).single()).isEqualTo(2);
        assertThat(jdbc.sql("""
                SELECT domestic_transaction_limit = 20 AND expires_at - created_at = interval '30 days'
                  FROM debit_card WHERE id = :id
                """).param("id", card.getId()).query(Boolean.class).single()).isTrue();
    }

    private static DebitCardPolicy policy(int expiry, String maximum) {
        var limit = new LimitRange(BigDecimal.ZERO, BigDecimal.ONE, new BigDecimal(maximum));
        return new DebitCardPolicy(true, false, expiry, limit, limit, limit, limit,
                DebitCardPolicy.ActivationVerification.EMAIL_OTP, 4, 3, 60, true, 24, BigDecimal.ZERO, true);
    }

    private boolean tryPersist(UUID account, CountDownLatch start) throws InterruptedException {
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new IllegalStateException("The test did not start");
        }
        try {
            persistCard(account);
            return true;
        } catch (DataIntegrityViolationException duplicate) {
            return false;
        }
    }

    private DebitCard persistCard(UUID account) {
        byte[] encrypted = new byte[45];
        byte[] digest = new byte[32];
        random.nextBytes(encrypted);
        random.nextBytes(digest);
        var now = Instant.now().truncatedTo(ChronoUnit.MICROS);
        var limit = Money.positive(new BigDecimal("20"));
        return new TransactionTemplate(transactions).execute(status -> cards.saveAndFlush(
                DebitCard.issue(UUID.randomUUID(), account, encrypted, digest, "4312",
                        now.plus(30, ChronoUnit.DAYS), new Limits(limit, limit, limit, limit), now)));
    }

}
