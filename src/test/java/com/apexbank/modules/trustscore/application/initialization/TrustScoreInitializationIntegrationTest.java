package com.apexbank.modules.trustscore.application.initialization;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.application.identity.CustomerIdentityProvisioner;
import com.apexbank.modules.configuration.application.BankConfigurationService;
import com.apexbank.modules.trustscore.domain.score.TrustScore;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreHistoryRepository;
import com.apexbank.modules.trustscore.infrastructure.persistence.score.TrustScoreRepository;
import com.apexbank.shared.exception.ApexBankException;
import jakarta.persistence.EntityManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.annotation.Transactional;

import static com.apexbank.modules.trustscore.application.initialization.TrustScoreTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import(TestcontainersConfiguration.class)
@ActiveProfiles("test")
@SpringBootTest
@Transactional
class TrustScoreInitializationIntegrationTest {

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private Clock clock;

    @Autowired
    private EntityManager entityManager;

    @Autowired
    private CustomerIdentityProvisioner provisioner;

    @Autowired
    private BankConfigurationService configurationService;

    @Autowired
    private TrustScoreInitializationService initializationService;

    @Autowired
    private TrustScoreRepository scoreRepository;

    @Autowired
    private TrustScoreHistoryRepository historyRepository;

    @ParameterizedTest
    @ValueSource(ints = {1, 37, 100})
    void initializesConfiguredScoreAndMatchingHistory(
            int configuredScore
    ) {

        insertConfiguration(jdbc, configuredScore);

        UUID accountId = UUID.randomUUID();

        UUID customerId = createCustomer(
                jdbc,
                provisioner,
                accountId,
                "9876543210"
        );

        Instant before = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        UUID scoreId = initializationService.initialize(
                customerId
        );

        Instant after = clock.instant()
                .truncatedTo(ChronoUnit.MICROS);

        assertThat(scoreId)
                .isNotNull()
                .isNotEqualTo(customerId)
                .isNotEqualTo(accountId);

        entityManager.clear();

        TrustScore score = scoreRepository
                .findByCustomerId(customerId)
                .orElseThrow();

        assertThat(score.getId()).isEqualTo(scoreId);

        assertThat(score.getCustomerId())
                .isEqualTo(customerId);

        assertThat(score.getCurrentScore())
                .isEqualTo(configuredScore);

        assertThat(score.getCreatedAt())
                .isBetween(before, after);

        assertThat(score.getUpdatedAt())
                .isEqualTo(score.getCreatedAt());

        assertThat(scoreCount(jdbc, customerId))
                .isEqualTo(1L);

        assertThat(historyCount(jdbc, scoreId))
                .isEqualTo(1L);

        assertThat(historyRepository
                .findByTrustScoreIdOrderByCreatedAtDescIdDesc(
                        scoreId
                ))
                .singleElement()
                .satisfies(history -> {

                    assertThat(history.getId()).isNotNull();

                    assertThat(history.getTrustScoreId())
                            .isEqualTo(scoreId);

                    assertThat(history.getPreviousScore())
                            .isNull();

                    assertThat(history.getNewScore())
                            .isEqualTo(configuredScore);

                    assertThat(history.getReason())
                            .isEqualTo("CUSTOMER_REGISTRATION");

                    assertThat(history.getCreatedAt())
                            .isEqualTo(score.getCreatedAt());
                });
    }

    @Test
    void readsEffectiveConfigurationFromPostgreSQL() {

        insertConfiguration(jdbc, 25);

        assertThat(configurationService.getInitialTrustScore())
                .isEqualTo(25);

        updateInitialScore(jdbc, 80);

        entityManager.clear();

        assertThat(configurationService.getInitialTrustScore())
                .isEqualTo(80);
    }

    @Test
    void rejectsMissingCustomer() {

        insertConfiguration(jdbc, 50);

        assertThatThrownBy(() ->
                initializationService.initialize(
                        UUID.randomUUID()
                )
        )
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Customer does not exist");
    }

    @Test
    void rejectsUserAccountIdInsteadOfCustomerId() {

        insertConfiguration(jdbc, 50);

        UUID accountId = UUID.randomUUID();

        createCustomer(
                jdbc,
                provisioner,
                accountId,
                "9876543210"
        );

        assertThatThrownBy(() ->
                initializationService.initialize(accountId)
        )
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Customer does not exist");
    }

    @Test
    void rejectsNullCustomerId() {

        assertThatThrownBy(() ->
                initializationService.initialize(null)
        )
                .isInstanceOf(NullPointerException.class)
                .hasMessageContaining("customerId");
    }

    @Test
    void rejectsDuplicateInitialization() {

        insertConfiguration(jdbc, 50);

        UUID customerId = customer();

        UUID scoreId = initializationService.initialize(
                customerId
        );

        assertThatThrownBy(() ->
                initializationService.initialize(customerId)
        )
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already initialized");

        assertThat(scoreCount(jdbc, customerId))
                .isEqualTo(1L);

        assertThat(historyCount(jdbc, scoreId))
                .isEqualTo(1L);
    }

    @Test
    void missingConfigurationPreventsInitialization() {

        UUID customerId = customer();

        assertPolicyUnavailable(customerId);

        assertThat(scoreCount(jdbc, customerId))
                .isZero();
    }

    @Test
    void unprovisionedInitialScoreDoesNotBreakOtpOperations() {

        insertLegacyOtpConfiguration(jdbc);

        BankConfigurationService.OtpSettings settings =
                configurationService.getOtpSettings();

        assertThat(settings.length()).isEqualTo(6);

        assertThat(settings.maxAttempts()).isEqualTo(5);

        assertThat(settings.validityDuration())
                .isEqualTo(Duration.ofSeconds(300));

        assertThat(settings.consumptionDuration())
                .isEqualTo(Duration.ofSeconds(120));

        assertThat(settings.resendCooldown())
                .isEqualTo(Duration.ofSeconds(30));

        UUID customerId = customer();

        assertPolicyUnavailable(customerId);

        assertThat(scoreCount(jdbc, customerId))
                .isZero();
    }

    private UUID customer() {

        return createCustomer(
                jdbc,
                provisioner,
                UUID.randomUUID(),
                "9876543210"
        );
    }

    private void assertPolicyUnavailable(UUID customerId) {

        assertThatThrownBy(() ->
                initializationService.initialize(customerId)
        )
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo(
                                            "TRUST_SCORE_POLICY_UNAVAILABLE"
                                    );

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE
                                    );
                        }
                );
    }
}