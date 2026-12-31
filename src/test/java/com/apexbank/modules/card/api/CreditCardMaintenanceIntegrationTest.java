package com.apexbank.modules.card.api;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.scheduled.CreditCardMaintenanceRequested;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.application.CreditCardMaintenance;
import com.apexbank.modules.card.domain.CreditCard;
import com.apexbank.modules.card.domain.CreditCardBillingCycle;
import com.apexbank.modules.card.application.DebitCardSecurity;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.configuration.application.DebitCardConfiguration;
import com.apexbank.modules.configuration.domain.CreditCardPolicy;
import com.apexbank.modules.organization.application.configuration.ManageDebitCardConfiguration;
import com.apexbank.shared.money.Money;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.card.domain.CreditCardBillingCycle.BUSINESS_ZONE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "apexbank.finance.central-ledger.injection-retention=PT1H",
        "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.upi.bank-suffix=credit.test"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, DebitCardHttpIntegrationTest.RedisInfrastructure.class,
        CreditCardHttpIntegrationTest.BillingClock.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CreditCardMaintenanceIntegrationTest extends DebitCardFixtures {
    @Autowired private CreditCardMaintenance maintenance;
    @Autowired private CreditCardHttpIntegrationTest.AdjustableClock clock;
    @Autowired private ManageDebitCardConfiguration adminSettings;
    @Autowired private DebitCardSecurity security;
    @Autowired private EntityManager records;
    @Autowired private DataSource dataSource;

    @DynamicPropertySource
    static void secrets(DynamicPropertyRegistry registry) {
        for (String setting : List.of("encryption-key", "fingerprint-key", "pin-pepper")) {
            byte[] bytes = new byte[32];
            new SecureRandom().nextBytes(bytes);
            String secret = Base64.getEncoder().encodeToString(bytes);
            registry.add("apexbank.card.debit." + setting, () -> secret);
        }
    }

    @Test
    void maintenanceContinuesBeyondTwoPagesAndRecoversAContendedItem() throws Exception {
        var statementDate = LocalDate.ofInstant(clock.instant(), BUSINESS_ZONE).plusDays(5);
        var dueDate = statementDate.plusDays(15);
        var backlog = seedBacklog(statementDate);
        clock.moveTo(dueDate.atStartOfDay(BUSINESS_ZONE).plusHours(1).toInstant());
        var job = new CreditCardMaintenanceRequested(() -> Integer.MAX_VALUE);

        assertThatThrownBy(() -> jdbc.sql("""
                UPDATE credit_card_billing_cycle SET automatic_payment_outcome = 'PAID', automatic_payment_attempted_at = :now
                WHERE id = :cycle
                """).param("now", clock.instant().atOffset(ZoneOffset.UTC)).param("cycle", backlog.getFirst()).update())
                .isInstanceOf(DataIntegrityViolationException.class).hasStackTraceContaining("requires matching outcome and financial event");

        assertThatThrownBy(() -> maintenance.run(new CreditCardMaintenanceRequested(() -> 30_000)))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("time available=false");
        assertThat(completedAutomaticAttempts(backlog)).isZero();

        try (var workers = Executors.newFixedThreadPool(2)) {
            workers.submit(() -> {
                Thread.currentThread().interrupt();
                try {
                    assertThatThrownBy(() -> maintenance.run(job)).isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("time available=false");
                } finally {
                    Thread.interrupted();
                }
            }).get(10, TimeUnit.SECONDS);
        }
        assertThat(completedAutomaticAttempts(backlog)).isZero();

        try (var connection = dataSource.getConnection();
             var lock = connection.prepareStatement("SELECT id FROM credit_card_billing_cycle WHERE id = ? FOR UPDATE")) {
            connection.setAutoCommit(false);
            lock.setObject(1, backlog.getFirst());
            try (var locked = lock.executeQuery()) {
                assertThat(locked.next()).isTrue();
                assertThatThrownBy(() -> maintenance.run(job)).isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("Credit card maintenance incomplete");
                assertThat(completedAutomaticAttempts(backlog)).isEqualTo(204);
            } finally {
                connection.rollback();
            }
        }
        try (var workers = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var first = workers.submit(() -> runAfter(start, job));
            var second = workers.submit(() -> runAfter(start, job));
            start.countDown();
            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        }
        maintenance.run(job);
        assertThat(completedAutomaticAttempts(backlog)).isEqualTo(205);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log a JOIN credit_card_billing_cycle c ON a.entity_id = c.id::text
                WHERE c.id IN (:cycles) AND a.action = 'CREDIT_CARD_AUTOMATIC_PAYMENT_ALREADY_PAID'
                """).param("cycles", backlog).query(Long.class).single()).isEqualTo(205);

        clock.moveTo(dueDate.plusDays(1).atStartOfDay(BUSINESS_ZONE).plusHours(1).toInstant());
        WakeFixture.dispatchDue(transactions, jdbc, clock, "CREDIT_CARD_MAINTENANCE", () -> maintenance.run(job));
        maintenance.run(job);
        assertThat(jdbc.sql("""
                SELECT count(*) FROM credit_card_billing_cycle
                WHERE id IN (:cycles) AND assessed_at IS NOT NULL AND assessed_interest = 0 AND assessed_late_fee = 0
                """).param("cycles", backlog).query(Long.class).single()).isEqualTo(205);
        assertThat(jdbc.sql("SELECT count(*) FROM financial_transaction WHERE credit_card_billing_cycle_id IN (:cycles)")
                .param("cycles", backlog).query(Long.class).single()).isZero();
    }

    private Void runAfter(CountDownLatch start, CreditCardMaintenanceRequested job) throws InterruptedException {
        if (!start.await(5, TimeUnit.SECONDS)) {
            throw new AssertionError("Overlapping maintenance did not start");
        }
        maintenance.run(job);
        return null;
    }

    private List<UUID> seedBacklog(LocalDate statementDate) {
        var customer = actor(UserRole.CUSTOMER);
        UUID owner = jdbc.sql("SELECT id FROM customer WHERE user_account_id = :user").param("user", customer.userId())
                .query(UUID.class).single();
        var billing = new CreditCardPolicy.Billing(statementDate.getDayOfMonth(), 15, null, null, null);
        var limit = new CreditCardPolicy.CreditLimit(BigDecimal.TEN, BigDecimal.valueOf(100), BigDecimal.valueOf(500));
        var policy = new CreditCardPolicy(18, 70, 60, 205, 24, 365, limit,
                new CreditCardPolicy.Security(CreditCardPolicy.ActivationVerification.SESSION, 4, 3, 60, false),
                24, true, BigDecimal.ZERO, billing, null);
        var version = adminSettings.current(admin, DebitCardConfiguration.CREDIT_KEY).version();
        adminSettings.update(admin, DebitCardConfiguration.CREDIT_KEY, policy, version, "Seed maintenance policy history");

        LocalDate openedDate = statementDate.minusDays(1);
        var issuedAt = openedDate.atStartOfDay(BUSINESS_ZONE).toInstant();
        var billedAt = statementDate.atStartOfDay(BUSINESS_ZONE).toInstant();
        return new TransactionTemplate(transactions).execute(tx -> {
            var ids = new ArrayList<UUID>();
            for (int i = 0; i < 205; i++) {
                var id = UUID.randomUUID();
                var number = security.generateCreditCardNumber(id, owner);
                records.persist(CreditCard.issue(id, owner, branch, number.ciphertext(), number.fingerprint(),
                        number.lastFour(), new Money(limit.initial()), issuedAt, issuedAt.plus(Duration.ofDays(365))));
                var paid = CreditCardBillingCycle.open(id, openedDate, billing, Money.ZERO, issuedAt);
                paid.bill(billedAt);
                records.persist(paid);
                records.persist(paid.openNext(billing, Money.ZERO, billedAt));
                ids.add(paid.getId());
            }
            return jdbcOrderAfterFlush(ids);
        });
    }

    private List<UUID> jdbcOrderAfterFlush(List<UUID> ids) {
        records.flush();
        return jdbc.sql("SELECT id FROM credit_card_billing_cycle WHERE id IN (:ids) ORDER BY id")
                .param("ids", ids).query(UUID.class).list();
    }

    private long completedAutomaticAttempts(List<UUID> cycles) {
        return jdbc.sql("""
                SELECT count(*) FROM credit_card_billing_cycle
                WHERE id IN (:cycles) AND automatic_payment_outcome = 'ALREADY_PAID'
                """).param("cycles", cycles).query(Long.class).single();
    }
}
