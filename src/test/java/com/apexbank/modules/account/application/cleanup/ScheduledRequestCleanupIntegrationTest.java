package com.apexbank.modules.account.application.cleanup;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.amazonaws.services.lambda.runtime.Context;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.account.application.branchtransfer.BranchTransferExpiry;
import com.apexbank.modules.account.application.cleanup.ScheduledRequestCleanup.Result;
import com.apexbank.modules.account.application.closure.AccountClosures;
import com.apexbank.modules.account.application.moneyrequest.MoneyRequests;
import com.apexbank.modules.account.application.quotation.PaymentQuotes;
import com.apexbank.modules.account.infrastructure.persistence.RequestCleanupScheduleStore;
import com.apexbank.modules.account.infrastructure.persistence.RequestCleanupScheduleStore.Progress;
import com.apexbank.modules.account.infrastructure.scheduling.ScheduledJobsHandler;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.card.support.DebitCardFixtures;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.customer.application.profile.ProfileChangeExpiry;
import com.apexbank.modules.organization.application.funding.BranchFundingRequests;
import com.apexbank.shared.time.DatabaseTime;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.dao.DataAccessException;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "apexbank.account.request-cleanup-enabled=true", "apexbank.upi.bank-suffix=cleanup.test",
        "apexbank.finance.central-ledger.injection-retention=PT1H", "apexbank.organization.branch-creation-retention=PT1H",
        "apexbank.account.opening-retention=PT1H"
})
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, ScheduledRequestCleanupIntegrationTest.Time.class})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ScheduledRequestCleanupIntegrationTest extends DebitCardFixtures {
    private static final Instant FIRST_SLOT = Instant.parse("2029-12-31T23:30:00Z");
    private static final LocalDate FIRST_DATE = LocalDate.of(2030, 1, 1);
    private static final Instant APPLICATION_NOW = FIRST_SLOT.plusNanos(123_456_999);
    private static final Instant APPLICATION_CUTOFF = APPLICATION_NOW.truncatedTo(ChronoUnit.MICROS);
    private static final Result EMPTY_BATCH = new Result(0, 0, 0, 0, 0);
    private static final String MONEY = "money_request";
    private static final String CLOSURE = "account_closure_request";
    private static final String BRANCH = "branch_transfer_request";
    private static final String PROFILE = "customer_profile_change_request";
    private static final String BRANCH_AUDIT = "BRANCH_TRANSFER_REQUEST_EXPIRED";
    private static final String PROFILE_AUDIT = "CUSTOMER_PROFILE_CHANGE_EXPIRED";

    @Autowired
    private PaymentQuotes paymentQuotes;

    @Autowired private ScheduledRequestCleanup runner;
    @Autowired private RequestCleanupScheduleStore schedule;
    @Autowired private DatabaseTime databaseTime;
    @Autowired private MutableClock clock;
    @Autowired private BankConfigurationService configuration;
    @Autowired private MoneyRequests moneyRequests;
    @Autowired private AccountClosures closures;
    @Autowired private BranchTransferExpiry branchTransfers;
    @Autowired private ProfileChangeExpiry profileChanges;
    @Autowired private AuditRecorder audit;
    @Autowired private BranchFundingRequests fundingRequests;
    @Autowired private ConfigurableApplicationContext application;

    private UUID destination;
    private Actor destinationManager;
    private UUID payer;
    private UUID moneyAccount;

    @BeforeAll
    @Override
    protected void prepareBank() {
        super.prepareBank();
        destinationManager = actor(UserRole.MANAGER);
        destination = createBranchFor(destinationManager);
        payer = customer(actor(UserRole.CUSTOMER));
        moneyAccount = account();
    }

    @BeforeEach
    void preparePass() {
        jdbc.sql("DELETE FROM money_request").update();
        jdbc.sql("DELETE FROM payment_quote").update();
        jdbc.sql("DELETE FROM account_closure_request").update();
        jdbc.sql("DELETE FROM branch_transfer_request WHERE status LIKE 'PENDING_%'").update();
        jdbc.sql("DELETE FROM customer_profile_change_request WHERE status = 'PENDING'").update();
        jdbc.sql("DELETE FROM request_cleanup_schedule").update();
        jdbc.sql("INSERT INTO request_cleanup_schedule (id) VALUES (1)").update();
        policy(5, 1);
        clock.now = APPLICATION_NOW;
    }

    @ParameterizedTest
    @CsvSource({"2029-12-31T23:29:59.999999999Z,false", "2029-12-31T23:30:00Z,true", "2030-01-01T12:00:00Z,true"})
    void firstPassWaitsForTodaysIndiaHour(String now, boolean due) {
        clock.now = Instant.parse(now);
        if (due) {
            assertThat(runner.runDueBatch(() -> 20_000)).contains(EMPTY_BATCH);
            assertThat(progress()).isEqualTo(new Progress(FIRST_DATE, null));
        } else {
            assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
            assertThat(progress()).isEqualTo(new Progress(null, null));
        }
    }

    @Test
    void removesOnlyExpiredPaymentQuotes() {
        UUID expired = paymentQuote(databaseTime.now().minusSeconds(1));
        UUID current = paymentQuote(databaseTime.now().plusSeconds(300));

        WakeFixture.dispatchDue(transactions, jdbc, clock, "REQUEST_CLEANUP",
                () -> assertThat(tick()).isEqualTo(new Result(0, 0, 0, 0, 1)));
        assertThat(exists("payment_quote", expired)).isFalse();
        assertThat(exists("payment_quote", current)).isTrue();
    }

    private UUID paymentQuote(Instant expiry) {
        return jdbc.sql("""
                INSERT INTO payment_quote (id, user_account_id, instruction_digest, expires_at)
                SELECT gen_random_uuid(), user_account_id, repeat('0', 64), :expiry FROM customer WHERE id = :customer
                RETURNING id
                """).param("customer", payer).param("expiry", expiry.atOffset(java.time.ZoneOffset.UTC))
                .query(UUID.class).single();
    }

    @Test
    void midnightCadenceUsesIndiaDatesAndNeverReopensOrMovesBackward() {
        policy(0, 1);
        clock.now = Instant.parse("2029-12-31T18:29:59.999999Z");
        assertThat(tick()).isEqualTo(EMPTY_BATCH);
        assertThat(progress().lastCompletedSlot()).isEqualTo(FIRST_DATE.minusDays(1));
        clock.now = Instant.parse("2029-12-31T18:30:00Z");
        assertThat(tick()).isEqualTo(EMPTY_BATCH);
        assertThat(progress().lastCompletedSlot()).isEqualTo(FIRST_DATE);
        policy(1, 1);
        clock.now = Instant.parse("2029-12-31T20:00:00Z");
        assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
        clock.now = Instant.parse("2029-12-30T20:00:00Z");
        assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
        assertThat(progress().lastCompletedSlot()).isEqualTo(FIRST_DATE);
        clock.now = Instant.parse("2030-01-01T19:30:00Z");
        assertThat(tick()).isEqualTo(EMPTY_BATCH);
        assertThat(progress().lastCompletedSlot()).isEqualTo(FIRST_DATE.plusDays(1));
    }

    @Test
    void thirtyDayCadenceSkipsMissedDatesAndUsesTheCurrentPolicy() {
        policy(5, 30);
        tick();
        clock.now = FIRST_SLOT.plus(30, ChronoUnit.DAYS).minus(1, ChronoUnit.MICROS);
        assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
        clock.now = FIRST_SLOT.plus(92, ChronoUnit.DAYS);
        tick();
        assertThat(progress().lastCompletedSlot()).isEqualTo(FIRST_DATE.plusDays(90));
        assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
        policy(5, 1);
        tick();
        assertThat(progress().lastCompletedSlot()).isEqualTo(FIRST_DATE.plusDays(92));
    }

    @Test
    void optInProfileAndLiveBudgetGateBothEntryAndClaim() {
        UUID expired = money(databaseTime.now().minusSeconds(60));
        for (String[] profiles : List.of(new String[0], new String[]{"other"}, new String[]{"prod"},
                new String[]{"local", "prod"}, new String[]{"test", "prod"})) {
            var env = environment(true, profiles);
            env.setDefaultProfiles("local");
            assertThat(restarted(env).runDueBatch(() -> { throw new AssertionError("Budget should not be read"); })).isEmpty();
        }
        assertThat(restarted(environment(false, "test")).runDueBatch(() -> 20_000)).isEmpty();
        assertThat(runner.runDueBatch(() -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return 19_999;
        })).isEmpty();
        var calls = new AtomicInteger();
        assertThat(runner.runDueBatch(() -> calls.getAndIncrement() == 0 ? 20_000 : 19_999)).isEmpty();
        assertThat(calls).hasValue(2);
        assertThat(progress()).isEqualTo(new Progress(null, null));
        assertThat(exists(MONEY, expired)).isTrue();
        var checks = new AtomicInteger();
        assertThat(restarted(environment(true, "local")).runDueBatch(() -> {
            if (checks.incrementAndGet() == 2) {
                assertThat(jdbc.sql("SHOW transaction_isolation").query(String.class).single()).isEqualTo("read committed");
                assertThat(jdbc.sql("SHOW statement_timeout").query(String.class).single()).isEqualTo("5s");
            }
            return 20_000;
        })).contains(new Result(1, 0, 0, 0, 0));
        assertThat(checks).hasValue(2);
    }

    @Test
    void missingProgressOrPolicyAndAmbientTransactionLeaveRowsUntouched() {
        UUID expired = money(databaseTime.now().minusSeconds(60));
        jdbc.sql("DELETE FROM request_cleanup_schedule").update();
        assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM request_cleanup_schedule").query(Integer.class).single()).isZero();
        jdbc.sql("INSERT INTO request_cleanup_schedule (id) VALUES (1)").update();
        String settings = jdbc.sql("SELECT to_jsonb(c)::text FROM bank_configuration c").query(String.class).single();
        jdbc.sql("DELETE FROM bank_configuration").update();
        try {
            assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
        } finally {
            jdbc.sql("INSERT INTO bank_configuration SELECT * FROM jsonb_populate_record(NULL::bank_configuration, CAST(:s AS jsonb))")
                    .param("s", settings).update();
        }
        assertThatThrownBy(() -> inTransaction().execute(status -> runner.runDueBatch(() -> 20_000)))
                .isInstanceOf(IllegalTransactionStateException.class);
        assertThat(progress()).isEqualTo(new Progress(null, null));
        assertThat(exists(MONEY, expired)).isTrue();
    }

    @ParameterizedTest
    @ValueSource(ints = {24, 25, 26})
    void batchBoundaryUsesDeadlineThenIdAndAllowsAnEmptyFinalTick(int count) {
        Instant deadline = databaseTime.now().minusSeconds(60);
        money(deadline.minusSeconds(1));
        for (int i = 1; i < count; i++) {
            money(deadline);
        }
        List<UUID> ordered = jdbc.sql("SELECT id FROM money_request ORDER BY valid_till, id").query(UUID.class).list();
        assertThat(tick()).isEqualTo(new Result(Math.min(count, 25), 0, 0, 0, 0));
        assertThat(jdbc.sql("SELECT id FROM money_request").query(UUID.class).list())
                .containsExactlyElementsOf(ordered.subList(Math.min(count, 25), count));
        if (count >= 25) {
            assertThat(progress().activePass().slot()).isEqualTo(FIRST_DATE);
            assertThat(tick()).isEqualTo(new Result(count - 25, 0, 0, 0, 0));
        }
        assertThat(progress()).isEqualTo(new Progress(FIRST_DATE, null));
        assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
    }

    @Test
    void allStoresShareTheTransactionAndFreezeBothCutoffsAcrossRestartAndPolicyChanges() {
        Instant dbBefore = databaseTime.now();
        for (int i = 0; i < 26; i++) {
            var owner = actor(UserRole.CUSTOMER);
            UUID account = zeroBalanceAccount(owner);
            money(dbBefore.minusSeconds(1));
            closure(account, "REJECTED", dbBefore.minusSeconds(1));
            transfer(account, APPLICATION_CUTOFF);
            profile(customer(owner), APPLICATION_CUTOFF);
        }
        assertThat(tick()).isEqualTo(new Result(25, 25, 25, 25, 0));
        var active = progress().activePass();
        assertThat(active.slot()).isEqualTo(FIRST_DATE);
        assertThat(active.applicationCutoff()).isEqualTo(APPLICATION_CUTOFF);
        assertThat(active.databaseCutoff()).isBetween(dbBefore, databaseTime.now());
        assertThat(active.databaseCutoff().getNano() % 1_000).isZero();
        assertThat(progress().lastCompletedSlot()).isNull();

        money(active.databaseCutoff());
        UUID lateMoney = money(active.databaseCutoff().plus(1, ChronoUnit.MICROS));
        UUID account = zeroBalanceAccount(actor(UserRole.CUSTOMER));
        closure(account, "REJECTED", active.databaseCutoff());
        UUID lateClosure = closure(account, "PENDING", active.databaseCutoff().plus(1, ChronoUnit.MICROS));
        UUID lateTransfer = transfer(account, APPLICATION_CUTOFF.plus(1, ChronoUnit.MICROS));
        UUID lateProfile = profile(customer(actor(UserRole.CUSTOMER)), APPLICATION_CUTOFF.plus(1, ChronoUnit.MICROS));

        policy(23, 30);
        clock.now = FIRST_SLOT.plus(10, ChronoUnit.DAYS);
        var restarted = restarted(environment(true, "test"));
        assertThat(restarted.runDueBatch(() -> 20_000)).contains(new Result(2, 2, 1, 1, 0));
        assertThat(progress()).isEqualTo(new Progress(FIRST_DATE, null));
        assertThat(exists(MONEY, lateMoney)).isTrue();
        assertThat(exists(CLOSURE, lateClosure)).isTrue();
        assertThat(exists(BRANCH, lateTransfer)).isTrue();
        assertThat(exists(PROFILE, lateProfile)).isTrue();
        assertThat(restarted.runDueBatch(() -> 20_000)).isEmpty();
        clock.now = Instant.parse("2030-01-31T17:30:00Z");
        assertThat(restarted.runDueBatch(() -> 20_000)).contains(new Result(1, 1, 1, 1, 0));
        assertThat(progress()).isEqualTo(new Progress(FIRST_DATE.plusDays(30), null));
    }

    @Test
    void wireEventChecksTheLiveBudgetRollsBackAndRetriesOneDurableBatchAtATime() throws Exception {
        var requests = allTypes();
        Instant expired = databaseTime.now().minusSeconds(120);
        for (int i = 0; i < 25; i++) {
            money(expired);
        }
        var context = mock(Context.class);
        var handler = wireHandler();
        when(context.getRemainingTimeInMillis()).thenReturn(30_000, 20_000, 19_999);
        assertThat(wireTick(handler, context)).isEqualTo("null");
        assertAllExist(requests, true);
        assertThat(progress()).isEqualTo(new Progress(null, null));

        when(context.getRemainingTimeInMillis()).thenReturn(20_000);
        jdbc.sql("""
                ALTER TABLE audit_log ADD CONSTRAINT reject_wire_cleanup
                CHECK (action <> 'CUSTOMER_PROFILE_CHANGE_EXPIRED') NOT VALID
                """).update();
        try {
            assertThatThrownBy(() -> wireTick(handler, context)).isInstanceOf(DataAccessException.class);
            assertAllExist(requests, true);
            assertThat(jdbc.sql("SELECT count(*) FROM money_request").query(Integer.class).single()).isEqualTo(26);
            assertThat(audits(BRANCH_AUDIT, requests.get(2))).isZero();
            assertThat(progress()).isEqualTo(new Progress(null, null));
        } finally {
            jdbc.sql("ALTER TABLE audit_log DROP CONSTRAINT reject_wire_cleanup").update();
        }
        assertThat(wireTick(handler, context)).isEqualTo("null");
        assertThat(jdbc.sql("SELECT id FROM money_request").query(UUID.class).list()).containsExactly(requests.getFirst());
        assertThat(progress().activePass().slot()).isEqualTo(FIRST_DATE);
        assertExpiryAudits(requests);
        assertThat(wireTick(wireHandler(), context)).isEqualTo("null");
        assertAllExist(requests, false);
        assertThat(progress()).isEqualTo(new Progress(FIRST_DATE, null));
        UUID later = money(expired);
        assertThat(wireTick(handler, context)).isEqualTo("null");
        assertThat(exists(MONEY, later)).isTrue();
        assertExpiryAudits(requests);
    }

    @Test
    void competingTickSkipsLockedProgressAndDuplicateTickDoesNothing() throws Exception {
        UUID expired = money(databaseTime.now().minusSeconds(60));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var context = mock(Context.class);
        when(context.getRemainingTimeInMillis()).thenAnswer(invocation -> {
            if (calls.incrementAndGet() == 4) {
                entered.countDown();
                await(release);
            }
            return 20_000;
        });
        var competitor = mock(Context.class);
        when(competitor.getRemainingTimeInMillis()).thenReturn(20_000);
        var handler = wireHandler();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> wireTick(handler, context));
            try {
                await(entered);
                var second = pool.submit(() -> wireTick(handler, competitor));
                assertThat(second.get(2, TimeUnit.SECONDS)).isEqualTo("null");
                assertThat(exists(MONEY, expired)).isTrue();
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("null");
        }
        assertThat(exists(MONEY, expired)).isFalse();
        assertThat(wireTick(handler, competitor)).isEqualTo("null");
        assertThat(progress()).isEqualTo(new Progress(FIRST_DATE, null));
    }

    private ScheduledJobsHandler wireHandler() {
        var handler = new ScheduledJobsHandler();
        ReflectionTestUtils.setField(handler, "applicationContext", application);
        return handler;
    }

    private static String wireTick(ScheduledJobsHandler handler, Context context) throws IOException {
        var response = new ByteArrayOutputStream();
        var payload = "{\"type\":\"REQUEST_CLEANUP\"}".getBytes(StandardCharsets.UTF_8);
        handler.handleRequest(new ByteArrayInputStream(payload), response, context);
        return response.toString(StandardCharsets.UTF_8);
    }

    @Test
    void skippedRequestLocksCanBeCollectedByTheNextPass() throws Exception {
        List<UUID> locked = allTypes();
        List<UUID> available = allTypes();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            inTransaction().executeWithoutResult(status -> {
                var tables = List.of(MONEY, CLOSURE, BRANCH, PROFILE);
                for (int i = 0; i < tables.size(); i++) {
                    jdbc.sql("SELECT id FROM " + tables.get(i) + " WHERE id = :id FOR UPDATE")
                            .param("id", locked.get(i)).query(UUID.class).single();
                }
                try {
                    assertThat(pool.submit(this::tick).get(3, TimeUnit.SECONDS)).isEqualTo(new Result(1, 1, 1, 1, 0));
                } catch (Exception failure) {
                    throw new AssertionError(failure);
                }
                assertAllExist(locked, true);
                assertAllExist(available, false);
            });
        }
        clock.now = FIRST_SLOT.plus(1, ChronoUnit.DAYS);
        assertThat(tick()).isEqualTo(new Result(1, 1, 1, 1, 0));
        assertAllExist(locked, false);
        assertExpiryAudits(locked);
        assertExpiryAudits(available);
    }

    @ParameterizedTest
    @CsvSource({"audit_log,action <> 'CUSTOMER_PROFILE_CHANGE_EXPIRED'", "request_cleanup_schedule,last_completed_slot IS NULL"})
    void auditOrProgressFailureRollsBackAllFourStoresAndAllowsRetry(String table, String condition) {
        List<UUID> expired = allTypes();
        jdbc.sql("ALTER TABLE " + table + " ADD CONSTRAINT reject_request_cleanup CHECK (" + condition + ") NOT VALID").update();
        try {
            assertThatThrownBy(this::tick).isInstanceOf(DataAccessException.class);
            assertAllExist(expired, true);
            assertThat(audits(BRANCH_AUDIT, expired.get(2))).isZero();
            assertThat(audits(PROFILE_AUDIT, expired.get(3))).isZero();
            assertThat(progress()).isEqualTo(new Progress(null, null));
        } finally {
            jdbc.sql("ALTER TABLE " + table + " DROP CONSTRAINT reject_request_cleanup").update();
        }
        assertThat(tick()).isEqualTo(new Result(1, 1, 1, 1, 0));
        assertAllExist(expired, false);
        assertExpiryAudits(expired);
        assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
        assertExpiryAudits(expired);
    }

    @Test
    void deletesOnlyEligibleTemporaryRowsAndPreservesBusinessHistory() {
        var expired = allTypes();
        Instant dbNow = databaseTime.now();
        Instant dbExpired = dbNow.minusSeconds(60);
        Instant dbFuture = dbNow.plus(1, ChronoUnit.DAYS);
        var preserved = new ArrayList<Preserved>();
        preserved.add(snapshot(MONEY, money(dbFuture)));
        UUID liveClosureAccount = zeroBalanceAccount(actor(UserRole.CUSTOMER));
        preserved.add(snapshot(CLOSURE, closure(liveClosureAccount, "PENDING", dbFuture)));
        preserved.add(snapshot(CLOSURE, closure(liveClosureAccount, "REJECTED", dbFuture)));
        UUID rejected = closure(liveClosureAccount, "REJECTED", dbExpired);

        var coolingOwner = actor(UserRole.CUSTOMER);
        UUID coolingAccount = zeroBalanceAccount(coolingOwner);
        jdbc.sql("""
                UPDATE upi SET account_id = :account, status = 'ACTIVE' WHERE customer_id = :owner AND type = 'DEFAULT_PHONE'
                """).param("account", coolingAccount).param("owner", customer(coolingOwner)).update();
        jdbc.sql("""
                UPDATE account SET status = 'CLOSURE_COOLING', closure_cooling_ends_at = now() + interval '90 days'
                WHERE id = :id
                """).param("id", coolingAccount).update();
        UUID approved = closure(coolingAccount, "APPROVED", dbExpired);
        inTransaction().executeWithoutResult(status -> audit.recordActorEvent(branchManager.userId(), "MANAGER", branch,
                "ACCOUNT_CLOSURE_APPROVED", "ACCOUNT_CLOSURE_REQUEST", approved.toString()));
        UUID decision = jdbc.sql("SELECT id FROM audit_log WHERE entity_id = :id").param("id", approved.toString())
                .query(UUID.class).single();
        UUID phoneUpi = jdbc.sql("SELECT id FROM upi WHERE customer_id = :id AND type = 'DEFAULT_PHONE'")
                .param("id", customer(coolingOwner)).query(UUID.class).single();
        preserved.add(snapshot("account", coolingAccount));
        preserved.add(snapshot("upi", phoneUpi));
        preserved.add(snapshot("audit_log", decision));
        preserved.add(snapshot("account", moneyAccount));
        jdbc.sql("SELECT id FROM financial_transaction ORDER BY id").query(UUID.class).list()
                .forEach(id -> preserved.add(snapshot("financial_transaction", id)));
        UUID receipt = jdbc.sql("""
                INSERT INTO idempotency_record (id, user_account_id, operation_type, idempotency_key_digest,
                    request_fingerprint, status, result_reference, result_snapshot, created_at, updated_at, expires_at)
                SELECT gen_random_uuid(), c.user_account_id, 'MONEY_REQUEST_CREATE', repeat('a', 64), repeat('b', 64),
                    'COMPLETED', :request, '{"amount":1.25}', now(), now(), now() + interval '1 day'
                FROM account a JOIN customer c ON c.id = a.customer_id WHERE a.id = :account RETURNING id
                """).param("request", expired.getFirst()).param("account", moneyAccount).query(UUID.class).single();
        preserved.add(snapshot("idempotency_record", receipt));

        UUID awaitingDestination = transfer(zeroBalanceAccount(actor(UserRole.CUSTOMER)), APPLICATION_CUTOFF);
        sourceApproves(awaitingDestination);
        UUID liveDestination = transfer(zeroBalanceAccount(actor(UserRole.CUSTOMER)), APPLICATION_CUTOFF.plus(1, ChronoUnit.MICROS));
        sourceApproves(liveDestination);
        preserved.add(snapshot(BRANCH, liveDestination));
        preserved.add(snapshot(BRANCH, transfer(zeroBalanceAccount(actor(UserRole.CUSTOMER)), APPLICATION_CUTOFF.plusSeconds(1))));
        for (String state : List.of("SCHEDULED", "PROCESSING", "FAILED")) {
            UUID transfer = transfer(zeroBalanceAccount(actor(UserRole.CUSTOMER)), APPLICATION_CUTOFF);
            sourceApproves(transfer);
            jdbc.sql("""
                    UPDATE branch_transfer_request SET status = 'SCHEDULED', destination_manager_id = :manager,
                        destination_assignment_id = :assignment, destination_reviewed_at = source_reviewed_at,
                        scheduled_at = TIMESTAMPTZ '2029-12-31 20:30:00+00'
                    WHERE id = :id
                    """).param("manager", destinationManager.employeeId()).param("assignment", assignment(destination))
                    .param("id", transfer).update();
            if (!state.equals("SCHEDULED")) {
                jdbc.sql("UPDATE branch_transfer_request SET status = 'PROCESSING' WHERE id = :id").param("id", transfer).update();
            }
            if (state.equals("FAILED")) {
                jdbc.sql("""
                        UPDATE branch_transfer_request SET status = 'FAILED', resolved_at = scheduled_at, outcome = 'INELIGIBLE'
                        WHERE id = :id
                        """).param("id", transfer).update();
            }
            preserved.add(snapshot(BRANCH, transfer));
        }
        UUID cancelled = transfer(zeroBalanceAccount(actor(UserRole.CUSTOMER)), APPLICATION_CUTOFF);
        jdbc.sql("""
                UPDATE branch_transfer_request SET status = 'CANCELLED', resolved_at = created_at,
                    outcome = 'CANCELLED_BY_CUSTOMER' WHERE id = :id
                """).param("id", cancelled).update();
        preserved.add(snapshot(BRANCH, cancelled));

        preserved.add(snapshot(PROFILE, profile(customer(actor(UserRole.CUSTOMER)), APPLICATION_CUTOFF.plus(1, ChronoUnit.MICROS))));
        for (String state : List.of("APPROVED", "REJECTED")) {
            UUID request = profile(customer(actor(UserRole.CUSTOMER)), APPLICATION_CUTOFF);
            jdbc.sql("""
                    UPDATE customer_profile_change_request SET status = :state, review_manager_id = :manager,
                        review_assignment_id = :assignment, decided_at = created_at, decision_reason = 'Fixture decision'
                    WHERE id = :id
                    """).param("state", state).param("manager", branchManager.employeeId()).param("assignment", assignment(branch))
                    .param("id", request).update();
            preserved.add(snapshot(PROFILE, request));
        }
        var funding = fundingRequests.create(branchManager, branch, key(), new BigDecimal("100.00"), "Synthetic funding request");
        preserved.add(snapshot("branch_funding_request", funding.requestId()));
        UUID notification = jdbc.sql("""
                INSERT INTO notification (id, event_id, recipient_id, category, type, priority, title, message,
                    reference_type, reference_id, branch_id, created_at, valid_until)
                VALUES (gen_random_uuid(), gen_random_uuid(), :admin, 'FINANCIAL', 'FUNDING_REQUEST_PENDING', 'NORMAL',
                    'Synthetic funding notice', 'Fixture funding notice', 'BRANCH_FUNDING_REQUEST', :funding, :branch,
                    now() - interval '2 days', now() - interval '1 day') RETURNING id
                """).param("admin", admin.userId()).param("funding", funding.requestId()).param("branch", branch)
                .query(UUID.class).single();
        preserved.add(snapshot("notification", notification));

        assertThat(tick()).isEqualTo(new Result(1, 3, 2, 1, 0));
        assertAllExist(expired, false);
        assertThat(exists(CLOSURE, approved)).isFalse();
        assertThat(exists(CLOSURE, rejected)).isFalse();
        assertThat(exists(BRANCH, awaitingDestination)).isFalse();
        assertThat(audits(BRANCH_AUDIT, awaitingDestination)).isOne();
        assertExpiryAudits(expired);
        assertThat(runner.runDueBatch(() -> 20_000)).isEmpty();
        assertExpiryAudits(expired);
        for (var item : preserved) {
            assertThat(snapshot(item.table(), item.id())).isEqualTo(item);
        }
    }

    private UUID assignment(UUID branchId) {
        return jdbc.sql("SELECT id FROM branch_manager_assignment WHERE branch_id = :branch AND status = 'ACTIVE'")
                .param("branch", branchId).query(UUID.class).single();
    }

    private void sourceApproves(UUID request) {
        jdbc.sql("""
                UPDATE branch_transfer_request SET status = 'PENDING_DESTINATION_BRANCH_APPROVAL',
                    source_manager_id = :manager, source_assignment_id = :assignment, source_reviewed_at = created_at
                WHERE id = :id
                """).param("manager", branchManager.employeeId()).param("assignment", assignment(branch)).param("id", request).update();
    }

    private Preserved snapshot(String table, UUID id) {
        String json = jdbc.sql("SELECT to_jsonb(row)::text FROM " + table + " row WHERE id = :id")
                .param("id", id).query(String.class).single();
        return new Preserved(table, id, json);
    }

    private record Preserved(String table, UUID id, String json) {}

    private List<UUID> allTypes() {
        var owner = actor(UserRole.CUSTOMER);
        UUID account = zeroBalanceAccount(owner);
        Instant dbExpired = databaseTime.now().minusSeconds(60);
        return List.of(money(dbExpired), closure(account, "PENDING", dbExpired), transfer(account, APPLICATION_CUTOFF),
                profile(customer(owner), APPLICATION_CUTOFF));
    }

    private void assertAllExist(List<UUID> rows, boolean expected) {
        assertThat(exists(MONEY, rows.get(0))).isEqualTo(expected);
        assertThat(exists(CLOSURE, rows.get(1))).isEqualTo(expected);
        assertThat(exists(BRANCH, rows.get(2))).isEqualTo(expected);
        assertThat(exists(PROFILE, rows.get(3))).isEqualTo(expected);
    }

    private void assertExpiryAudits(List<UUID> rows) {
        assertThat(audits(BRANCH_AUDIT, rows.get(2))).isOne();
        assertThat(audits(PROFILE_AUDIT, rows.get(3))).isOne();
    }

    private Result tick() {
        return runner.runDueBatch(() -> 30_000).orElseThrow();
    }

    private Progress progress() {
        return inTransaction().execute(status -> schedule.tryLock().orElseThrow());
    }

    private TransactionTemplate inTransaction() {
        return new TransactionTemplate(transactions);
    }

    private void policy(int hour, int days) {
        jdbc.sql("UPDATE bank_configuration SET request_cleanup_hour_ist = :hour, request_cleanup_interval_days = :days")
                .param("hour", hour).param("days", days).update();
    }

    private ScheduledRequestCleanup restarted(MockEnvironment environment) {
        return new ScheduledRequestCleanup(clock, databaseTime, environment, configuration, schedule,
                moneyRequests, closures, branchTransfers, profileChanges, paymentQuotes, jdbc, transactions);
    }

    private static MockEnvironment environment(boolean enabled, String... profiles) {
        var env = new MockEnvironment().withProperty("apexbank.account.request-cleanup-enabled", Boolean.toString(enabled));
        env.setActiveProfiles(profiles);
        return env;
    }

    private UUID customer(Actor owner) {
        return jdbc.sql("SELECT id FROM customer WHERE user_account_id = :id").param("id", owner.userId()).query(UUID.class).single();
    }

    private UUID money(Instant deadline) {
        return jdbc.sql("""
                INSERT INTO money_request (id, requester_customer_id, payer_customer_id, requester_account_id,
                    requester_upi_snapshot, requester_account_number_snapshot, requester_display_name_snapshot,
                    payer_upi_snapshot, payer_display_name_snapshot, amount, status, created_at, valid_till)
                SELECT gen_random_uuid(), customer_id, :payer, id, 'fixture-payee@cleanup.test', account_number,
                       'Synthetic Payee', 'fixture-payer@cleanup.test', 'Synthetic Payer', 1.25, 'PENDING', :created, :deadline
                FROM account WHERE id = :account RETURNING id
                """).param("account", moneyAccount).param("payer", payer).param("created", utc(deadline.minusSeconds(3600)))
                .param("deadline", utc(deadline)).query(UUID.class).single();
    }

    private UUID closure(UUID account, String status, Instant deadline) {
        return jdbc.sql("""
                INSERT INTO account_closure_request (id, account_id, customer_id, status, created_at, valid_till, reviewed_at, reviewed_by)
                SELECT gen_random_uuid(), id, customer_id, :status, :created, :deadline,
                    CASE WHEN :status <> 'PENDING' THEN :created END, CASE WHEN :status <> 'PENDING' THEN :manager END
                FROM account WHERE id = :account RETURNING id
                """).param("account", account).param("manager", branchManager.employeeId()).param("status", status)
                .param("created", utc(deadline.minusSeconds(3600))).param("deadline", utc(deadline)).query(UUID.class).single();
    }

    private UUID transfer(UUID account, Instant deadline) {
        return jdbc.sql("""
                INSERT INTO branch_transfer_request (id, account_id, customer_id, source_branch_id, destination_branch_id,
                    validity_policy_version, status, created_at, valid_till)
                SELECT gen_random_uuid(), a.id, a.customer_id, a.branch_id, :destination, h.version,
                    'PENDING_CURRENT_BRANCH_APPROVAL', :deadline - make_interval(days => (h.value->>'validityDays')::int), :deadline
                FROM account a CROSS JOIN configuration_history h
                WHERE a.id = :account AND h.setting_key = 'branchTransferValidityPolicy' RETURNING id
                """).param("destination", destination).param("account", account).param("deadline", utc(deadline))
                .query(UUID.class).single();
    }

    private UUID profile(UUID customer, Instant deadline) {
        return jdbc.sql("""
                INSERT INTO customer_profile_change_request (id, customer_id, branch_id, validity_policy_version,
                    proposed_changes, original_values, reason, created_at, valid_till, status)
                SELECT gen_random_uuid(), :customer, :branch, h.version, '{"fullName":"Synthetic New Name"}',
                    '{"fullName":"Debit Card Customer"}', 'Fixture update',
                    :deadline - make_interval(days => (h.value->>'validityDays')::int), :deadline, 'PENDING'
                FROM configuration_history h WHERE h.setting_key = 'profileChangeValidityPolicy' RETURNING id
                """).param("customer", customer).param("branch", branch).param("deadline", utc(deadline)).query(UUID.class).single();
    }

    private boolean exists(String table, UUID id) {
        return jdbc.sql("SELECT EXISTS (SELECT FROM " + table + " WHERE id = :id)").param("id", id).query(Boolean.class).single();
    }

    private int audits(String action, UUID id) {
        return jdbc.sql("""
                SELECT count(*) FROM audit_log
                WHERE action = :action AND entity_id = :id AND user_account_id IS NULL AND actor_role IS NULL
                """)
                .param("action", action).param("id", id.toString()).query(Integer.class).single();
    }

    private static OffsetDateTime utc(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(4, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Time {
        @Bean @Primary MutableClock cleanupClock() {
            return new MutableClock();
        }
    }

    static final class MutableClock extends Clock {
        private volatile Instant now = APPLICATION_NOW;

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(instant(), zone); }
        @Override public Instant instant() { return now; }
    }
}
