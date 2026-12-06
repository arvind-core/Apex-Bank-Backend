package com.apexbank.modules.upi.application.initialization;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.trustscore.application.initialization.TrustScoreInitializationService;
import com.apexbank.modules.upi.domain.identity.Upi;
import com.apexbank.modules.upi.domain.identity.UpiStatus;
import com.apexbank.modules.upi.domain.identity.UpiType;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.upi.application.initialization.UpiTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(properties = "apexbank.upi.bank-suffix=upi-test")
class DefaultUpiReservationIntegrationTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private CustomerIdentityProvisioner provisioner;

    @Autowired
    private TrustScoreInitializationService trustScoreService;

    @Autowired
    private DefaultUpiReservationService reservationService;

    @Autowired
    private Clock clock;

    @Test
    void requiresExistingTransaction() {

        assertThatThrownBy(() ->
                reservationService.reserve(UUID.randomUUID())
        ).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void rejectsReadOnlyTransaction() {

        TransactionTemplate transaction = transaction();
        transaction.setReadOnly(true);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        reservationService.reserve(UUID.randomUUID())
                )
        )
                .isInstanceOf(IllegalTransactionStateException.class)
                .hasMessageContaining("writable transaction");
    }

    @Test
    void rejectsUnknownCustomer() {

        assertThatThrownBy(() ->
                transaction().executeWithoutResult(status ->
                        reservationService.reserve(UUID.randomUUID())
                )
        )
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Customer does not exist");
    }

    @Test
    void rejectsNullCustomerIdentifier() {

        assertThatThrownBy(() ->
                transaction().executeWithoutResult(status ->
                        reservationService.reserve(null)
                )
        )
                .isInstanceOf(NullPointerException.class)
                .hasMessage("customerId must not be null");
    }

    @Test
    void usesPersistedPhoneAndCreatesReservedIdentity() {

        transaction().executeWithoutResult(status -> {

            UUID customerId = createCustomer(
                    jdbc,
                    provisioner,
                    UUID.randomUUID(),
                    "8765432109"
            );

            Instant before = clock.instant()
                    .truncatedTo(ChronoUnit.MICROS);

            UUID upiId = reservationService.reserve(customerId);

            Instant after = clock.instant()
                    .truncatedTo(ChronoUnit.MICROS);

            assertThat(upiId).isNotNull();

            entityManager.clear();

            Upi upi = entityManager.find(Upi.class, upiId);

            assertThat(upi).isNotNull();

            assertThat(upi.getCustomerId())
                    .isEqualTo(customerId);

            assertThat(upi.getUpiAddress())
                    .isEqualTo("8765432109@upi-test");

            assertThat(upi.getType())
                    .isEqualTo(UpiType.DEFAULT_PHONE);

            assertThat(upi.getStatus())
                    .isEqualTo(UpiStatus.RESERVED);

            assertThat(upi.getAccountId()).isNull();

            assertThat(upi.getCreatedAt())
                    .isBetween(before, after);

            assertThat(upi.getUpdatedAt())
                    .isEqualTo(upi.getCreatedAt());

            assertThat(upiCount(jdbc, customerId))
                    .isEqualTo(1);

            status.setRollbackOnly();
        });
    }

    @Test
    void commitsReservationAndRejectsDuplicateInitialization() {

        UUID accountId = UUID.randomUUID();

        try {

            UUID customerId = transaction().execute(status ->
                    createCustomer(
                            jdbc, provisioner, accountId, PHONE
                    )
            );

            UUID upiId = transaction().execute(status ->
                    reservationService.reserve(customerId)
            );

            assertThat(upiId).isNotNull();

            assertThat(upiCount(jdbc, customerId))
                    .isEqualTo(1);

            assertThatThrownBy(() ->
                    transaction().executeWithoutResult(status ->
                            reservationService.reserve(customerId)
                    )
            )
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("already reserved");

            UUID persistedId = jdbc.sql("""
                    SELECT id FROM upi
                    WHERE customer_id = :id
                    """)
                    .param("id", customerId)
                    .query(UUID.class)
                    .single();

            assertThat(persistedId).isEqualTo(upiId);

            assertThat(upiCount(jdbc, customerId))
                    .isEqualTo(1);

        } finally {
            cleanup(accountId);
        }
    }

    @Test
    void callerRollbackRemovesReservation() {

        UUID accountId = UUID.randomUUID();

        try {

            UUID customerId = transaction().execute(status ->
                    createCustomer(
                            jdbc, provisioner, accountId, PHONE
                    )
            );

            transaction().executeWithoutResult(status -> {

                UUID upiId =
                        reservationService.reserve(customerId);

                assertThat(upiId).isNotNull();

                assertThat(upiCount(jdbc, customerId))
                        .isEqualTo(1);

                status.setRollbackOnly();
            });

            assertThat(upiCount(jdbc, customerId)).isZero();

            assertThat(jdbc.sql("""
                    SELECT COUNT(*) FROM customer
                    WHERE id = :id
                    """)
                    .param("id", customerId)
                    .query(Long.class)
                    .single()).isEqualTo(1);

        } finally {
            cleanup(accountId);
        }
    }

    @Test
    void rollsBackTogetherWithIdentityAndTrustScore() {

        UUID accountId = UUID.randomUUID();

        ProvisionedIds ids = transaction().execute(status -> {

            insertConfiguration(jdbc);

            UUID customerId = createCustomer(
                    jdbc, provisioner, accountId, PHONE
            );

            UUID scoreId = trustScoreService.initialize(
                    customerId
            );

            UUID upiId =
                    reservationService.reserve(customerId);

            ProvisionedIds created = new ProvisionedIds(
                    customerId, scoreId, upiId
            );

            assertGraphCount(accountId, created, 1);

            status.setRollbackOnly();

            return created;
        });

        assertThat(ids).isNotNull();

        assertGraphCount(accountId, ids, 0);
    }

    @Test
    void concurrentReservationAllowsExactlyOneWinner()
            throws Exception {

        UUID accountId = UUID.randomUUID();

        ExecutorService executor =
                Executors.newSingleThreadExecutor();

        CompletableFuture<Void> start =
                new CompletableFuture<>();

        CompletableFuture<Integer> competingPid =
                new CompletableFuture<>();

        try {

            UUID customerId = transaction().execute(status ->
                    createCustomer(
                            jdbc, provisioner, accountId, PHONE
                    )
            );

            Future<UUID> competingResult =
                    executor.submit(() -> {

                        await(start);

                        return transaction().execute(status -> {

                            jdbc.sql("""
                                    SET LOCAL statement_timeout = '25s'
                                    """).update();

                            competingPid.complete(backendPid());

                            return reservationService.reserve(
                                    customerId
                            );
                        });
                    });

            UUID winningId =
                    transaction().execute(status -> {

                        int winningPid = backendPid();

                        UUID upiId =
                                reservationService.reserve(
                                        customerId
                                );

                        assertThat(upiCount(jdbc, customerId))
                                .isEqualTo(1);

                        start.complete(null);

                        int otherPid = await(competingPid);

                        assertThat(otherPid)
                                .isNotEqualTo(winningPid);

                        awaitBlocked(winningPid, otherPid);

                        return upiId;
                    });

            assertThat(winningId).isNotNull();

            assertThatThrownBy(() ->
                    competingResult.get(30, TimeUnit.SECONDS)
            )
                    .isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage(
                            "Default UPI is already reserved for customer"
                    );

            assertThat(upiCount(jdbc, customerId))
                    .isEqualTo(1);

            assertThat(jdbc.sql("""
                    SELECT id FROM upi
                    WHERE customer_id = :id
                    """)
                    .param("id", customerId)
                    .query(UUID.class)
                    .single()).isEqualTo(winningId);

        } finally {

            start.cancel(false);
            executor.shutdownNow();

            if (!executor.awaitTermination(
                    30, TimeUnit.SECONDS
            )) {

                throw new IllegalStateException(
                        "Concurrency test worker did not terminate"
                );
            }

            cleanup(accountId);
        }
    }

    private void assertGraphCount(
            UUID accountId,
            ProvisionedIds ids,
            long expected
    ) {

        assertThat(count("""
                SELECT COUNT(*) FROM user_account
                WHERE id = :id
                """, accountId)).isEqualTo(expected);

        assertThat(count("""
                SELECT COUNT(*) FROM customer
                WHERE id = :id
                """, ids.customerId())).isEqualTo(expected);

        assertThat(count("""
                SELECT COUNT(*) FROM customer_preferences
                WHERE customer_id = :id
                """, ids.customerId())).isEqualTo(expected);

        assertThat(count("""
                SELECT COUNT(*) FROM trust_score
                WHERE id = :id
                """, ids.scoreId())).isEqualTo(expected);

        assertThat(count("""
                SELECT COUNT(*) FROM trust_score_history
                WHERE trust_score_id = :id
                """, ids.scoreId())).isEqualTo(expected);

        assertThat(count("""
                SELECT COUNT(*) FROM upi
                WHERE id = :id
                """, ids.upiId())).isEqualTo(expected);
    }

    private long count(String sql, UUID id) {

        return jdbc.sql(sql)
                .param("id", id)
                .query(Long.class)
                .single();
    }

    private int backendPid() {

        return jdbc.sql("SELECT pg_backend_pid()")
                .query(Integer.class)
                .single();
    }

    private void awaitBlocked(
            int blockingPid,
            int blockedPid
    ) {

        long deadline = System.nanoTime()
                + TimeUnit.SECONDS.toNanos(10);

        while (System.nanoTime() < deadline) {

            boolean blocked = jdbc.sql("""
                    SELECT :blockingPid = ANY(
                        pg_blocking_pids(:blockedPid)
                    )
                    """)
                    .param("blockingPid", blockingPid)
                    .param("blockedPid", blockedPid)
                    .query(Boolean.class)
                    .single();

            if (blocked) {
                return;
            }

            try {

                Thread.sleep(25);

            } catch (InterruptedException exception) {

                Thread.currentThread().interrupt();

                throw new IllegalStateException(
                        "Concurrency observation interrupted",
                        exception
                );
            }
        }

        throw new AssertionError(
                "Expected competing reservation to wait "
                        + "for the customer row lock"
        );
    }

    private static <T> T await(Future<T> future) {

        try {

            return future.get(10, TimeUnit.SECONDS);

        } catch (InterruptedException exception) {

            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Concurrency test interrupted",
                    exception
            );

        } catch (
                ExecutionException
                | TimeoutException exception
        ) {

            throw new IllegalStateException(
                    "Concurrency coordination failed",
                    exception
            );
        }
    }

    private TransactionTemplate transaction() {

        return new TransactionTemplate(transactionManager);
    }

    private void cleanup(UUID accountId) {

        transaction().executeWithoutResult(status ->
                cleanupCustomer(jdbc, accountId)
        );
    }

    private record ProvisionedIds(
            UUID customerId,
            UUID scoreId,
            UUID upiId
    ) {
    }
}