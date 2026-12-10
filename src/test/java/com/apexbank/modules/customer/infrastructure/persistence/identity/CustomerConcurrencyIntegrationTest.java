package com.apexbank.modules.customer.infrastructure.persistence.identity;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import java.sql.SQLException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.customer.infrastructure.persistence.identity.CustomerPersistenceTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
class CustomerConcurrencyIntegrationTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private CustomerIdentityProvisioner provisioner;

    @Autowired
    private CustomerIdentityService customerIdentityService;

    enum Conflict {
        USER_ACCOUNT,
        EMAIL,
        PHONE,
        TELEGRAM
    }

    @ParameterizedTest
    @EnumSource(Conflict.class)
    void concurrentCustomerCreationAllowsOnlyOneWinner(
            Conflict conflict
    ) throws Exception {

        UUID firstAccount = UUID.randomUUID();
        UUID secondAccount = UUID.randomUUID();

        try {
            insertAccount(jdbc, firstAccount, "CUSTOMER");
            insertAccount(jdbc, secondAccount, "CUSTOMER");

            UUID secondOwner =
                    conflict == Conflict.USER_ACCOUNT
                            ? firstAccount
                            : secondAccount;

            String secondEmail =
                    conflict == Conflict.EMAIL
                            ? "RACE.FIRST@EXAMPLE.COM"
                            : "race.second@example.com";

            String secondPhone =
                    conflict == Conflict.PHONE
                            ? "9123456780"
                            : "8123456780";

            Long secondTelegram =
                    conflict == Conflict.TELEGRAM
                            ? 200000001L
                            : 200000002L;

            List<Boolean> results = race(
                    () -> insertCustomer(
                            jdbc,
                            firstAccount,
                            "race.first@example.com",
                            "9123456780",
                            200000001L
                    ),
                    () -> insertCustomer(
                            jdbc,
                            secondOwner,
                            secondEmail,
                            secondPhone,
                            secondTelegram
                    )
            );

            assertThat(results)
                    .containsExactlyInAnyOrder(true, false);

            Long count = jdbc.sql("""
                    SELECT COUNT(*)
                    FROM customer
                    WHERE user_account_id IN (:first, :second)
                    """)
                    .param("first", firstAccount)
                    .param("second", secondAccount)
                    .query(Long.class)
                    .single();

            assertThat(count).isEqualTo(1L);

        } finally {
            cleanup(firstAccount);
            cleanup(secondAccount);
        }
    }

    @Test
    void concurrentPreferenceCreationAllowsOnlyOneRecord()
            throws Exception {

        UUID accountId = UUID.randomUUID();

        try {
            insertAccount(jdbc, accountId, "CUSTOMER");

            UUID customerId = insertCustomer(
                    jdbc,
                    accountId,
                    "preferences.race@example.com",
                    "7123456780",
                    null
            );

            List<Boolean> results = race(
                    () -> insertPreferences(
                            jdbc, customerId, false, true
                    ),
                    () -> insertPreferences(
                            jdbc, customerId, true, false
                    )
            );

            assertThat(results)
                    .containsExactlyInAnyOrder(true, false);

            assertThat(jdbc.sql("""
                    SELECT COUNT(*)
                    FROM customer_preferences
                    WHERE customer_id = :id
                    """)
                    .param("id", customerId)
                    .query(Long.class)
                    .single())
                    .isEqualTo(1L);

        } finally {
            cleanup(accountId);
        }
    }

    @Test
    void customerProvisioningParticipatesInCallerTransaction() {
        UUID accountId = UUID.randomUUID();

        AtomicReference<UUID> createdCustomerId =
                new AtomicReference<>();

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        try {
            assertThatThrownBy(() ->
                    transaction.executeWithoutResult(status -> {

                        insertAccount(
                                jdbc, accountId, "CUSTOMER"
                        );

                        UUID customerId = provisioner.provision(
                                accountId,
                                profile(
                                        "rollback@example.com",
                                        "6123456780"
                                ),
                                false,
                                true
                        );

                        createdCustomerId.set(customerId);

                        throw new IllegalStateException(
                                "Rollback probe"
                        );
                    })
            ).isInstanceOf(IllegalStateException.class)
                    .hasMessage("Rollback probe");

            assertThat(createdCustomerId.get()).isNotNull();

            assertThat(jdbc.sql("""
                    SELECT COUNT(*)
                    FROM user_account
                    WHERE id = :id
                    """)
                    .param("id", accountId)
                    .query(Long.class)
                    .single()).isZero();

            assertThat(jdbc.sql("""
                    SELECT COUNT(*)
                    FROM customer
                    WHERE user_account_id = :id
                    """)
                    .param("id", accountId)
                    .query(Long.class)
                    .single()).isZero();

            assertThat(jdbc.sql("""
                    SELECT COUNT(*)
                    FROM customer_preferences
                    WHERE customer_id = :id
                    """)
                    .param("id", createdCustomerId.get())
                    .query(Long.class)
                    .single()).isZero();

        } finally {
            cleanup(accountId);
        }
    }

    @Test
    void provisionerRequiresExistingTransaction() {
        assertThatThrownBy(() -> provisioner.provision(
                UUID.randomUUID(),
                profile("customer@example.com", "9876543210"),
                false,
                false
        )).isInstanceOf(IllegalTransactionStateException.class);
    }

    @Test
    void customerPersistenceServiceRequiresExistingTransaction() {
        assertThatThrownBy(() -> customerIdentityService.create(
                UUID.randomUUID(),
                profile("customer@example.com", "9876543210"),
                false,
                false
        )).isInstanceOf(IllegalTransactionStateException.class);
    }

    private List<Boolean> race(
            Runnable firstOperation,
            Runnable secondOperation
    ) throws Exception {

        CyclicBarrier barrier = new CyclicBarrier(2);

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        try {
            Future<Boolean> first = executor.submit(
                    () -> attempt(barrier, firstOperation)
            );

            Future<Boolean> second = executor.submit(
                    () -> attempt(barrier, secondOperation)
            );

            return List.of(
                    first.get(30, TimeUnit.SECONDS),
                    second.get(30, TimeUnit.SECONDS)
            );

        } finally {
            executor.shutdownNow();

            if (!executor.awaitTermination(
                    20, TimeUnit.SECONDS
            )) {
                throw new IllegalStateException(
                        "Concurrency test workers did not terminate"
                );
            }
        }
    }

    private boolean attempt(
            CyclicBarrier barrier,
            Runnable operation
    ) {
        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        try {
            transaction.executeWithoutResult(status -> {

                jdbc.sql("""
                        SET LOCAL statement_timeout = '15s'
                        """)
                        .update();

                await(barrier);

                operation.run();
            });

            return true;

        } catch (DataIntegrityViolationException exception) {

            Throwable cause =
                    exception.getMostSpecificCause();

            assertThat(cause)
                    .isInstanceOf(SQLException.class);

            SQLException sqlException =
                    (SQLException) cause;

            // PostgreSQL unique_violation
            assertThat(sqlException.getSQLState())
                    .isEqualTo("23505");

            return false;
        }
    }

    private static void await(CyclicBarrier barrier) {
        try {
            barrier.await(10, TimeUnit.SECONDS);

        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();

            throw new IllegalStateException(
                    "Concurrency test interrupted",
                    exception
            );

        } catch (Exception exception) {
            throw new IllegalStateException(
                    "Concurrency test barrier failed",
                    exception
            );
        }
    }

    private void cleanup(UUID accountId) {
        jdbc.sql("""
                DELETE FROM customer_preferences
                WHERE customer_id IN (
                    SELECT id
                    FROM customer
                    WHERE user_account_id = :accountId
                )
                """)
                .param("accountId", accountId)
                .update();

        jdbc.sql("""
                DELETE FROM customer
                WHERE user_account_id = :accountId
                """)
                .param("accountId", accountId)
                .update();

        jdbc.sql("""
                DELETE FROM user_account
                WHERE id = :accountId
                """)
                .param("accountId", accountId)
                .update();
    }
}