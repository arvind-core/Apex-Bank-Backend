package com.apexbank.modules.upi.application.initialization;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.trustscore.application.initialization.TrustScoreInitializationService;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static com.apexbank.modules.upi.application.initialization.UpiTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest(properties = "apexbank.upi.bank-suffix=")
class UnconfiguredUpiIntegrationTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private CustomerIdentityProvisioner provisioner;

    @Autowired
    private TrustScoreInitializationService trustScoreService;

    @Autowired
    private DefaultUpiReservationService reservationService;

    @Test
    void customerIdentityRemainsOperational() {

        transaction().executeWithoutResult(status -> {

            UUID customerId = createCustomer(
                    jdbc,
                    provisioner,
                    UUID.randomUUID(),
                    PHONE
            );

            assertThat(customerId).isNotNull();

            assertThat(count("""
                    SELECT COUNT(*) FROM customer
                    WHERE id = :id
                    """, customerId)).isEqualTo(1);

            assertThat(upiCount(jdbc, customerId)).isZero();

            status.setRollbackOnly();
        });
    }

    @Test
    void unavailableSuffixRollsBackEntireCallerOperation() {

        UUID accountId = UUID.randomUUID();

        AtomicReference<UUID> customerId =
                new AtomicReference<>();

        AtomicReference<UUID> scoreId =
                new AtomicReference<>();

        assertThatThrownBy(() ->
                transaction().executeWithoutResult(status -> {

                    insertConfiguration(jdbc);

                    customerId.set(createCustomer(
                            jdbc,
                            provisioner,
                            accountId,
                            PHONE
                    ));

                    scoreId.set(trustScoreService.initialize(
                            customerId.get()
                    ));

                    assertThat(customerId.get()).isNotNull();
                    assertThat(scoreId.get()).isNotNull();

                    reservationService.reserve(customerId.get());
                })
        )
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("UPI bank suffix is missing or invalid");

        assertThat(customerId.get()).isNotNull();
        assertThat(scoreId.get()).isNotNull();

        assertThat(count("""
                SELECT COUNT(*) FROM user_account
                WHERE id = :id
                """, accountId)).isZero();

        assertThat(count("""
                SELECT COUNT(*) FROM customer
                WHERE id = :id
                """, customerId.get())).isZero();

        assertThat(count("""
                SELECT COUNT(*) FROM customer_preferences
                WHERE customer_id = :id
                """, customerId.get())).isZero();

        assertThat(count("""
                SELECT COUNT(*) FROM trust_score
                WHERE id = :id
                """, scoreId.get())).isZero();

        assertThat(count("""
                SELECT COUNT(*) FROM trust_score_history
                WHERE trust_score_id = :id
                """, scoreId.get())).isZero();

        assertThat(upiCount(jdbc, customerId.get())).isZero();
    }

    private long count(String sql, UUID id) {

        return jdbc.sql(sql)
                .param("id", id)
                .query(Long.class)
                .single();
    }

    private TransactionTemplate transaction() {

        return new TransactionTemplate(transactionManager);
    }
}