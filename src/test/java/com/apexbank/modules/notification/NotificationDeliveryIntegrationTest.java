package com.apexbank.modules.notification;

import com.apexbank.modules.account.infrastructure.scheduling.WakeFixture;
import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.audit.domain.AuditCommunication;
import com.apexbank.modules.notification.application.NotificationDelivery;
import com.apexbank.modules.notification.application.NotificationDelivery.Channel;
import com.apexbank.modules.notification.application.NotificationTelegramSender;
import com.apexbank.modules.notification.application.TelegramDeliveryFailure;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationCleanup;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationDeliveryStore;
import com.apexbank.modules.notification.infrastructure.persistence.NotificationReconciliation;
import com.apexbank.shared.notification.NotificationType;
import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@Testcontainers
class NotificationDeliveryIntegrationTest {
    private static final AtomicInteger PHONE_SUFFIX = new AtomicInteger();
    private static final String BODY = "A payment was completed.";
    private static final String TELEGRAM = "Apex Bank: Your Telegram connection was confirmed.";

    @Container
    static final GenericContainer<?> MAILPIT = new GenericContainer<>(DockerImageName.parse("axllent/mailpit:v1.33.1"))
            .withExposedPorts(1025, 8025)
            .waitingFor(Wait.forHttp("/readyz").forPort(8025).forStatusCode(200));

    @DynamicPropertySource
    static void smtp(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.host", MAILPIT::getHost);
        registry.add("spring.mail.port", () -> MAILPIT.getMappedPort(1025));
    }

    @Autowired private JdbcClient jdbc;
    @Autowired private NotificationDelivery delivery;
    @Autowired private NotificationDeliveryStore store;
    @Autowired private NotificationCleanup cleanup;
    @Autowired private NotificationReconciliation reconciliation;
    @Autowired private AuditRecorder audit;
    @Autowired private PlatformTransactionManager transactions;
    @MockitoBean private NotificationTelegramSender telegram;

    @BeforeEach
    void clearQueue() {
        jdbc.sql("DELETE FROM notification").update();
    }

    @ParameterizedTest
    @EnumSource(Channel.class)
    void demandPublicationSchedulesReceiptRecoveryAndIgnoresDuplicate(Channel channel) {
        var customer = customer();
        var observed = jdbc.sql("SELECT clock_timestamp()").query(java.time.OffsetDateTime.class).single();
        var clock = java.time.Clock.fixed(observed.toInstant().plusSeconds(30), java.time.ZoneOffset.UTC);
        String family = channel == Channel.EMAIL ? "NOTIFICATION_PUBLICATION" : "TELEGRAM_PUBLICATION";
        try (var queue = new WakeFixture(transactions, jdbc, clock, () -> {}, job -> {
            assertThat(job).isEqualTo(family);
            var receipt = delivery.reservePublication(channel).orElseThrow();
            delivery.completePublication(channel, receipt, true);
        }, family)) {
            var id = new TransactionTemplate(transactions).execute(tx -> createDelivery(customer, channel, false));
            assertThat(queue.messages).hasSize(1);
            var message = queue.messages.getFirst();
            queue.deliver(message, 150_000);
            assertThat(state(id)).isEqualTo("QUEUED:0:1:false");
            assertThat(queue.messages).hasSize(1);
            assertThat(queue.messages.getFirst().due()).isAfter(clock.instant());
            queue.deliver(message, 150_000);
            assertThat(state(id)).isEqualTo("QUEUED:0:1:false");
        }
    }

    @Test
    void committedAuditWakesReconciliationAndArmsPublicationExactlyOnce() {
        NotificationAssertions.reconcile(reconciliation, NotificationReconciliation.Source.AUDIT);
        NotificationAssertions.reconcile(reconciliation, NotificationReconciliation.Source.FINANCIAL);
        jdbc.sql("DELETE FROM notification").update();
        var customer = customer();
        var observed = jdbc.sql("SELECT clock_timestamp()").query(java.time.OffsetDateTime.class).single();
        var clock = java.time.Clock.fixed(observed.toInstant().plusSeconds(30), java.time.ZoneOffset.UTC);
        try (var queue = WakeFixture.forExistingWork(transactions, jdbc, clock, (job, slot) -> {
            if ("NOTIFICATION_RECONCILIATION".equals(job)) {
                assertThat(reconciliation.runBatch(NotificationReconciliation.Source.AUDIT)).isOne();
            } else {
                assertThat(job).isEqualTo("NOTIFICATION_PUBLICATION");
                var receipt = delivery.reservePublication(Channel.EMAIL).orElseThrow();
                delivery.completePublication(Channel.EMAIL, receipt, true);
            }
        }, "NOTIFICATION_RECONCILIATION", "NOTIFICATION_PUBLICATION")) {
            new TransactionTemplate(transactions).executeWithoutResult(_ -> passwordOutcome(customer));
            assertThat(queue.messages).hasSize(1);
            var reconciliationWake = queue.messages.getFirst();
            assertThat(notices(customer)).isZero();
            queue.drain(clock.instant());
            queue.deliver(reconciliationWake, 150_000);
            assertThat(notices(customer)).isOne();
            assertThat(jdbc.sql("""
                    SELECT d.status FROM notification_delivery d JOIN notification n ON n.id=d.notification_id
                    WHERE n.recipient_id=:id AND d.channel='EMAIL'
                    """).param("id", customer.userId()).query(String.class).single()).isEqualTo("QUEUED");
            assertThat(queue.messages).singleElement()
                    .satisfies(message -> assertThat(message.due()).isAfter(clock.instant()));
        }
    }

    @Test
    void unavailableOptionalWakeDoesNotRollBackTheMandatoryAuditOutcome() {
        NotificationAssertions.reconcile(reconciliation, NotificationReconciliation.Source.AUDIT);
        NotificationAssertions.reconcile(reconciliation, NotificationReconciliation.Source.FINANCIAL);
        var customer = customer();
        var now = jdbc.sql("SELECT clock_timestamp()").query(java.time.OffsetDateTime.class).single().toInstant();
        var clock = java.time.Clock.fixed(now.plusSeconds(30), java.time.ZoneOffset.UTC);
        try (var fixture = WakeFixture.forExistingWork(transactions, jdbc, clock,
                (job, slot) -> assertThat(reconciliation.runBatch(NotificationReconciliation.Source.AUDIT)).isPositive(),
                "NOTIFICATION_RECONCILIATION")) {
            fixture.uncertain = true;
            var tx = new TransactionTemplate(transactions);
            tx.executeWithoutResult(_ -> passwordOutcome(customer));
            tx.executeWithoutResult(_ -> passwordOutcome(customer));
            assertThat(fixture.messages).hasSize(1);
            assertThat(jdbc.sql("SELECT count(*) FROM worker_wake WHERE exhausted AND job='NOTIFICATION_RECONCILIATION'")
                    .query(Long.class).single()).isOne();
            assertThat(notices(customer)).isZero();

            fixture.uncertain = false;
            assertThat(fixture.repair("NOTIFICATION_RECONCILIATION")).isTrue();
            fixture.drain(clock.instant());
            assertThat(notices(customer)).isEqualTo(2);
        }
    }

    @Test
    void publishAndReceiptUseSeparateClaimsAndOnlyProviderAcceptanceMarksSent() throws Exception {
        var customer = customer();
        UUID row = createDelivery(customer, Channel.EMAIL, false);
        var first = delivery.reservePublication(Channel.EMAIL).orElseThrow();
        delivery.completePublication(Channel.EMAIL, first, false);
        assertThat(state(row)).isEqualTo("READY:0:1:false");
        makeDue(row);
        var retry = delivery.reservePublication(Channel.EMAIL).orElseThrow();
        delivery.completePublication(Channel.EMAIL, first, true);
        assertThat(state(row)).isEqualTo("PUBLISHING:0:2:false");
        delivery.completePublication(Channel.EMAIL, retry, true);
        assertThat(state(row)).isEqualTo("QUEUED:0:2:false");
        assertThat(delivery.receive(Channel.TELEGRAM, retry)).isFalse();
        assertThat(delivery.receive(Channel.EMAIL, first)).isFalse();
        assertThat(delivery.receive(Channel.EMAIL, retry)).isTrue();
        assertThat(delivery.receive(Channel.EMAIL, retry)).isFalse();
        assertThat(state(row)).isEqualTo("SENT:1:2:false");

        var raw = new URI("http", null, MAILPIT.getHost(), MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw", null, null);
        try (var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            var response = client.send(HttpRequest.newBuilder(raw).timeout(Duration.ofSeconds(5)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            assertThat(response.statusCode()).isEqualTo(200);
            var message = new MimeMessage(Session.getInstance(new Properties()), new ByteArrayInputStream(response.body()));
            assertThat(message.getRecipients(Message.RecipientType.TO)[0].toString()).isEqualTo(customer.email());
            assertThat(message.getSubject()).isEqualTo("Account update");
            assertThat(message.getContent().toString().strip()).isEqualTo(BODY);
        }
    }

    @Test
    void ignoresLegacyPinFailureOutcomesAndSuppressesAnAlreadyQueuedFalseEmail() {
        var customer = customer();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            for (String action : List.of("UPI_PIN_ATTEMPT_FAILED", "UPI_PIN_TEMPORARILY_BLOCKED", "UPI_PIN_SETUP")) {
                audit.recordActorOutcome(customer.userId(), "CUSTOMER", null, action, "CUSTOMER_UPI_PIN",
                        customer.id().toString(), AuditCommunication.user(NotificationType.UPI_PIN_CHANGED,
                                customer.userId(), customer.id()));
            }
        });
        UUID stale = jdbc.sql("""
                WITH notice AS (
                    INSERT INTO notification (id, event_id, recipient_id, category, type, priority, title, message,
                        reference_type, reference_id, created_at, valid_until)
                    SELECT gen_random_uuid(), a.id, :owner, 'SECURITY', 'UPI_PIN_CHANGED', 'HIGH',
                        'UPI PIN updated', 'Your UPI PIN was updated.', 'BUSINESS_OUTCOME', :customer,
                        now(), now() + interval '1 day'
                    FROM audit_log a WHERE a.user_account_id = :owner AND a.action = 'UPI_PIN_ATTEMPT_FAILED'
                    RETURNING id
                )
                INSERT INTO notification_delivery (id, notification_id, channel, destination_revision, due_at)
                SELECT gen_random_uuid(), n.id, 'EMAIL', c.notification_email_revision, now()
                FROM notice n JOIN customer c ON c.id = :customer
                RETURNING id
                """).param("owner", customer.userId()).param("customer", customer.id()).query(UUID.class).single();

        var receipt = delivery.reservePublication(Channel.EMAIL).orElseThrow();
        assertThat(receipt.deliveryId()).isEqualTo(stale);
        delivery.completePublication(Channel.EMAIL, receipt, true);
        assertThat(delivery.receive(Channel.EMAIL, receipt)).isTrue();
        assertThat(state(stale)).isEqualTo("SUPPRESSED:1:1:false");
        for (int replay = 0; replay < 2; replay++) {
            NotificationAssertions.reconcile(reconciliation, NotificationReconciliation.Source.AUDIT);
            assertThat(jdbc.sql("""
                    SELECT a.action FROM notification n JOIN audit_log a ON a.id = n.event_id
                    WHERE n.recipient_id = :owner AND n.type = 'UPI_PIN_CHANGED'
                    """).param("owner", customer.userId()).query(String.class).list())
                    .containsExactlyInAnyOrder("UPI_PIN_ATTEMPT_FAILED", "UPI_PIN_SETUP");
        }
        assertThat(jdbc.sql("""
                SELECT count(*) FROM audit_log WHERE user_account_id = :owner AND communication_type = 'UPI_PIN_CHANGED'
                """).param("owner", customer.userId()).query(Long.class).single()).isEqualTo(3);
    }

    @Test
    void competingClaimsAndAbandonmentPreserveAttemptAndOwnership() throws Exception {
        UUID row = createDelivery(customer(), Channel.TELEGRAM, false);
        var barrier = new CountDownLatch(2);
        NotificationDelivery.Receipt owner;
        try (var pool = Executors.newFixedThreadPool(2)) {
            var submissions = List.of(pool.submit(() -> {
                await(barrier);
                return store.claim(Channel.TELEGRAM, false);
            }), pool.submit(() -> {
                await(barrier);
                return store.claim(Channel.TELEGRAM, false);
            }));
            var first = submissions.getFirst().get(10, TimeUnit.SECONDS);
            var second = submissions.getLast().get(10, TimeUnit.SECONDS);
            assertThat(first.isPresent()).isNotEqualTo(second.isPresent());
            owner = first.orElseGet(second::orElseThrow);
        }
        assertThat(state(row)).isEqualTo("SENDING:1:0:false");
        makeDue(row);
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isTrue();
        store.completeSend(Channel.TELEGRAM, owner, NotificationDelivery.Outcome.SUPPRESSED);
        assertThat(state(row)).isEqualTo("SENT:2:0:false");
        verify(telegram).send(70123L, TELEGRAM);
    }

    @Test
    void honorsProviderThrottleAndTerminatesRejectedChatWithoutAffectingEmail() {
        var customer = customer();
        UUID row = createDelivery(customer, Channel.TELEGRAM, false);
        UUID mail = createDelivery(customer, Channel.EMAIL, false);
        doThrow(new TelegramDeliveryFailure(false, 95), new TelegramDeliveryFailure(true, 0))
                .when(telegram).send(anyLong(), anyString());
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isTrue();
        assertThat(state(row)).isEqualTo("READY:1:0:false");
        assertThat(jdbc.sql("""
                SELECT due_at >= last_attempt_at + interval '95 seconds' AND failure_code = 'PROVIDER_THROTTLED'
                FROM notification_delivery WHERE id = :id
                """).param("id", row).query(Boolean.class).single()).isTrue();
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isFalse();
        assertThat(delivery.sendLocal(Channel.EMAIL)).isTrue();
        assertThat(state(mail)).isEqualTo("SENT:1:0:false");
        makeDue(row);
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isTrue();
        assertThat(state(row)).isEqualTo("FAILED:2:0:false");
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isFalse();
    }

    @Test
    void bindsToTheOriginalRevisionEvenIfAnAddressOrChatReturns() {
        var customer = customer();
        UUID email = createDelivery(customer, Channel.EMAIL, false);
        UUID chat = createDelivery(customer, Channel.TELEGRAM, false);
        jdbc.sql("UPDATE customer SET email = 'replacement@example.test', telegram_chat_id = 70999 WHERE id = :id")
                .param("id", customer.id()).update();
        jdbc.sql("UPDATE customer SET email = :email, telegram_chat_id = 70123 WHERE id = :id")
                .param("id", customer.id()).param("email", customer.email()).update();

        assertThat(delivery.sendLocal(Channel.EMAIL)).isTrue();
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isTrue();
        assertThat(state(email)).isEqualTo("SUPPRESSED:1:0:false");
        assertThat(state(chat)).isEqualTo("SUPPRESSED:1:0:false");
        verifyNoInteractions(telegram);
    }

    @Test
    void ambiguousProviderFailureIsTerminal() {
        UUID row = createDelivery(customer(), Channel.TELEGRAM, false);
        doThrow(new IllegalStateException("simulated provider disconnect")).when(telegram).send(anyLong(), anyString());
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isTrue();
        assertThat(state(row)).isEqualTo("FAILED:1:0:true");
        makeDue(row);
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isFalse();
        verify(telegram).send(70123L, TELEGRAM);
    }

    @Test
    void providerTimeoutReleasesTheClaimAsAmbiguousWithoutHoldingTheInboxTransaction() {
        UUID row = createDelivery(customer(), Channel.TELEGRAM, false);
        var blocked = new CountDownLatch(1);
        doAnswer(invocation -> {
            blocked.await();
            return null;
        }).when(telegram).send(anyLong(), anyString());
        try {
            org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(Duration.ofSeconds(16),
                    () -> assertThat(delivery.sendLocal(Channel.TELEGRAM)).isTrue());
            assertThat(state(row)).isEqualTo("FAILED:1:0:true");
        } finally {
            blocked.countDown();
        }
    }

    @Test
    void lostCompletionAfterProviderAcceptanceRetiresTheClaimWithoutSendingAgain() {
        UUID row = createDelivery(customer(), Channel.TELEGRAM, false);
        jdbc.sql("""
                ALTER TABLE notification_delivery ADD CONSTRAINT test_cannot_complete
                CHECK (status <> 'SENT') NOT VALID
                """).update();
        try {
            assertThatThrownBy(() -> delivery.sendLocal(Channel.TELEGRAM)).isInstanceOf(DataIntegrityViolationException.class);
            assertThat(state(row)).isEqualTo("SENDING:1:0:false");
        } finally {
            jdbc.sql("ALTER TABLE notification_delivery DROP CONSTRAINT test_cannot_complete").update();
        }
        makeDue(row);
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isFalse();
        assertThat(state(row)).isEqualTo("FAILED:1:0:true");
        verify(telegram).send(70123L, TELEGRAM);
    }

    @Test
    void cleanupCascadesOnlyExpiredNoticesHonorsIntervalAndRejectsDuplicateChannels() {
        var customer = customer();
        UUID stale = createDelivery(customer, Channel.EMAIL, true);
        UUID retained = createDelivery(customer, Channel.EMAIL, false);
        assertThatThrownBy(() -> jdbc.sql("""
                INSERT INTO notification_delivery (id, notification_id, channel, destination_revision, due_at)
                SELECT gen_random_uuid(), notification_id, channel, destination_revision, now()
                FROM notification_delivery WHERE id = :id
                """).param("id", retained).update()).isInstanceOf(DataIntegrityViolationException.class);

        jdbc.sql("UPDATE notification_cleanup_schedule SET last_completed_at = NULL").update();
        assertThat(cleanup.runDueBatch()).isOne();
        assertThat(state(stale)).isNull();
        assertThat(state(retained)).isEqualTo("READY:0:0:false");
        UUID afterward = createDelivery(customer, Channel.EMAIL, true);
        assertThat(cleanup.runDueBatch()).isZero();
        assertThat(state(afterward)).isEqualTo("READY:0:0:false");
        jdbc.sql("UPDATE notification_cleanup_schedule SET last_completed_at = now() - interval '25 hours'").update();
        assertThat(cleanup.runDueBatch()).isOne();
        assertThat(state(afterward)).isNull();
        assertThat(jdbc.sql("SELECT count(*) FROM customer WHERE id = :id").param("id", customer.id())
                .query(Long.class).single()).isOne();
    }

    @Test
    void reconciliationSurvivesRollbackCreationFailureRestartAndCleanup() {
        var customer = customer();
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> {
            passwordOutcome(customer);
            status.setRollbackOnly();
        });
        reconciliation.runBatch(NotificationReconciliation.Source.AUDIT);
        assertThat(notices(customer)).isZero();

        tx.executeWithoutResult(status -> passwordOutcome(customer));
        assertThat(notices(customer)).isZero();
        jdbc.sql("ALTER TABLE notification ADD CONSTRAINT test_notification_creation_failure CHECK (type <> 'PASSWORD_CHANGED') NOT VALID").update();
        try {
            assertThatThrownBy(() -> reconciliation.runBatch(NotificationReconciliation.Source.AUDIT))
                    .isInstanceOf(DataIntegrityViolationException.class);
            assertThat(notices(customer)).isZero();
            assertThat(jdbc.sql("SELECT count(*) FROM audit_log WHERE communication_subject = :id")
                    .param("id", customer.userId()).query(Long.class).single()).isOne();
        } finally {
            jdbc.sql("ALTER TABLE notification DROP CONSTRAINT test_notification_creation_failure").update();
        }

        var restarted = new TransactionTemplate(transactions);
        restarted.executeWithoutResult(status -> reconciliation.runBatch(NotificationReconciliation.Source.AUDIT));
        assertThat(notices(customer)).isOne();
        assertThat(jdbc.sql("""
                SELECT count(*) FROM notification_delivery d JOIN notification n ON n.id = d.notification_id
                WHERE n.recipient_id = :id AND d.channel = 'EMAIL'
                """).param("id", customer.userId()).query(Long.class).single()).isOne();
        jdbc.sql("DELETE FROM notification WHERE recipient_id = :id").param("id", customer.userId()).update();
        assertThat(reconciliation.runBatch(NotificationReconciliation.Source.AUDIT)).isZero();
        assertThat(notices(customer)).isZero();
    }

    @Test
    void checkpointCannotOvertakeAnOlderTransactionThatCommitsLate() throws Exception {
        var customer = customer();
        var written = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newSingleThreadExecutor()) {
            var late = pool.submit(() -> new TransactionTemplate(transactions).executeWithoutResult(status -> {
                passwordOutcome(customer);
                written.countDown();
                try {
                    assertThat(release.await(8, TimeUnit.SECONDS)).isTrue();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(interrupted);
                }
            }));
            try {
                assertThat(written.await(8, TimeUnit.SECONDS)).isTrue();
                new TransactionTemplate(transactions).executeWithoutResult(status -> passwordOutcome(customer));
                reconciliation.runBatch(NotificationReconciliation.Source.AUDIT);
                assertThat(notices(customer)).isZero();
            } finally {
                release.countDown();
            }
            late.get(10, TimeUnit.SECONDS);
        }
        reconciliation.runBatch(NotificationReconciliation.Source.AUDIT);
        assertThat(notices(customer)).isEqualTo(2);
    }

    @Test
    void linkConfirmationSnapshotsOptionalTelegramAndMandatoryEmail() {
        var customer = customer();
        UUID revision = jdbc.sql("SELECT notification_telegram_revision FROM customer WHERE id = :id")
                .param("id", customer.id()).query(UUID.class).single();
        new TransactionTemplate(transactions).executeWithoutResult(status ->
                audit.recordActorOutcome(customer.userId(), "CUSTOMER", null, "TELEGRAM_LINKED", "CUSTOMER",
                        customer.id().toString(), AuditCommunication.user(NotificationType.TELEGRAM_LINKED, customer.userId(), revision)));
        reconciliation.runBatch(NotificationReconciliation.Source.AUDIT);
        assertThat(notices(customer)).isOne();
        jdbc.sql("UPDATE customer_preferences SET non_critical_telegram_enabled = false WHERE customer_id = :id")
                .param("id", customer.id()).update();
        assertThat(delivery.sendLocal(Channel.TELEGRAM)).isTrue();
        assertThat(jdbc.sql("""
                SELECT channel || ':' || status FROM notification_delivery d JOIN notification n ON n.id = d.notification_id
                WHERE n.recipient_id = :id
                """).param("id", customer.userId()).query(String.class).list())
                .containsExactlyInAnyOrder("EMAIL:READY", "TELEGRAM:SUPPRESSED");
        verifyNoInteractions(telegram);
    }

    @Test
    void newRetentionAppliesOnlyToNoticesCreatedAfterTheChange() {
        var customer = customer();
        var tx = new TransactionTemplate(transactions);
        tx.executeWithoutResult(status -> passwordOutcome(customer));
        reconciliation.runBatch(NotificationReconciliation.Source.AUDIT);
        jdbc.sql("""
                INSERT INTO bank_configuration (id, otp_length, otp_validity_seconds, otp_max_attempts,
                    otp_consumption_seconds, otp_resend_cooldown_seconds, created_at, updated_at, notification_retention_days)
                VALUES (1, 6, 300, 5, 120, 30, now(), now(), 2)
                ON CONFLICT (id) DO UPDATE SET notification_retention_days = 2
                """).update();
        try {
            tx.executeWithoutResult(status -> passwordOutcome(customer));
            reconciliation.runBatch(NotificationReconciliation.Source.AUDIT);
            assertThat(jdbc.sql("""
                    SELECT (extract(epoch FROM valid_until - created_at) / 86400)::int
                    FROM notification WHERE recipient_id = :id ORDER BY created_at
                    """).param("id", customer.userId()).query(Integer.class).list()).containsExactly(10, 2);
        } finally {
            jdbc.sql("UPDATE bank_configuration SET notification_retention_days = 10 WHERE id = 1").update();
        }
    }

    private void passwordOutcome(Customer customer) {
        audit.recordActorOutcome(customer.userId(), "CUSTOMER", null, "CUSTOMER_PASSWORD_CHANGED", "USER_ACCOUNT",
                customer.userId().toString(), AuditCommunication.user(NotificationType.PASSWORD_CHANGED,
                        customer.userId(), customer.userId()));
    }

    private long notices(Customer customer) {
        return jdbc.sql("SELECT count(*) FROM notification WHERE recipient_id = :id")
                .param("id", customer.userId()).query(Long.class).single();
    }

    private UUID createDelivery(Customer customer, Channel channel, boolean expired) {
        return jdbc.sql("""
                WITH notice AS (
                    INSERT INTO notification (id, event_id, recipient_id, category, type, priority, title, message,
                        created_at, valid_until)
                    VALUES (gen_random_uuid(), gen_random_uuid(), :userId, 'SECURITY',
                        CASE WHEN :channel = 'TELEGRAM' THEN 'TELEGRAM_LINKED' ELSE 'PASSWORD_CHANGED' END,
                        'HIGH', 'Account update', :body, now() - interval '2 days',
                        CASE WHEN :expired THEN now() - interval '1 day' ELSE now() + interval '1 day' END)
                    RETURNING id
                )
                INSERT INTO notification_delivery (id, notification_id, channel, destination_revision, due_at)
                SELECT gen_random_uuid(), n.id, :channel, CASE WHEN :channel = 'TELEGRAM'
                    THEN c.notification_telegram_revision ELSE c.notification_email_revision END, now()
                FROM notice n JOIN customer c ON c.id = :customer
                RETURNING id
                """).param("userId", customer.userId()).param("customer", customer.id()).param("channel", channel.name())
                .param("body", BODY).param("expired", expired).query(UUID.class).single();
    }

    private String state(UUID id) {
        return jdbc.sql("""
                SELECT concat(status, ':', attempt_count, ':', publication_count, ':', acceptance_uncertain::text)
                FROM notification_delivery WHERE id = :id
                """).param("id", id).query(String.class).optional().orElse(null);
    }

    private void makeDue(UUID id) {
        jdbc.sql("UPDATE notification_delivery SET due_at = now() - interval '1 second' WHERE id = :id")
                .param("id", id).update();
    }

    private Customer customer() {
        int sequence = PHONE_SUFFIX.incrementAndGet();
        jdbc.sql("UPDATE customer SET telegram_chat_id = NULL WHERE telegram_chat_id = 70123").update();
        String email = "notification-" + sequence + "@example.test";
        return jdbc.sql("""
                WITH account AS (
                    INSERT INTO user_account (id, login_id, password_hash, role, status, created_at, updated_at)
                    VALUES (gen_random_uuid(), :email, 'fixture-hash', 'CUSTOMER', 'ACTIVE', now(), now()) RETURNING id
                ), person AS (
                    INSERT INTO customer (id, user_account_id, full_name, date_of_birth, email, phone_number, telegram_chat_id,
                        address_line1, city, state, postal_code, country, created_at, updated_at)
                    SELECT gen_random_uuid(), id, 'Synthetic Customer', DATE '1990-01-01', :email, :phone, 70123,
                        'Test Address', 'Pune', 'Maharashtra', '411001', 'IN', now(), now() FROM account
                    RETURNING id, user_account_id, email
                ), preference AS (
                    INSERT INTO customer_preferences (customer_id, marketing_email_enabled, non_critical_telegram_enabled,
                        created_at, updated_at)
                    SELECT id, false, true, now(), now() FROM person
                    RETURNING customer_id
                )
                SELECT n.id, n.user_account_id, n.email FROM person n JOIN preference p ON p.customer_id = n.id
                """).param("email", email).param("phone", Long.toString(6100000000L + sequence))
                .query((row, index) -> new Customer(row.getObject(1, UUID.class), row.getObject(2, UUID.class),
                        row.getString(3))).single();
    }

    private static void await(CountDownLatch barrier) throws InterruptedException {
        barrier.countDown();
        assertThat(barrier.await(5, TimeUnit.SECONDS)).isTrue();
    }

    private record Customer(UUID id, UUID userId, String email) {}
}
