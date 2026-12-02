package com.apexbank.modules.auth.application;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.OtpChallenge;
import com.apexbank.modules.auth.domain.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.OtpPolicy;
import com.apexbank.modules.auth.domain.OtpPurpose;
import com.apexbank.modules.auth.domain.UserAccount;
import com.apexbank.modules.auth.domain.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.HmacOtpCodeHasher;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import({
        TestcontainersConfiguration.class,
        OtpChallengeIssuerIntegrationTest.FixedClockConfig.class
})
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpChallengeIssuerIntegrationTest {

    private static final Instant NOW =
            Instant.parse("2026-12-01T10:00:00Z");

    private static final String EMAIL =
            "customer@example.com";

    private static final OtpPolicy POLICY = new OtpPolicy(
            6,
            Duration.ofMinutes(5),
            3,
            Duration.ofMinutes(2)
    );

    @Autowired
    private OtpChallengeIssuer issuer;

    @Autowired
    private OtpChallengeRepository repository;

    @Autowired
    private UserAccountRepository userAccountRepository;

    @Autowired
    private HmacOtpCodeHasher hasher;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private PlatformTransactionManager transactionManager;

    // Real challenge issuance

    @Test
    void issuesLoginChallengeAndPersistsBoundVerifier() {
        UUID ownerId = createOwner().getId();

        var issued = issuer.issueLogin(
                ownerId,
                " Customer@Example.com ",
                POLICY
        );

        assertRealChallenge(
                issued,
                ownerId,
                OtpPurpose.LOGIN
        );
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void issuesRealRecoveryChallenge(OtpPurpose purpose) {
        UUID ownerId = createOwner().getId();

        var issued = issuer.issueRecovery(
                ownerId,
                purpose,
                EMAIL,
                POLICY
        );

        assertRealChallenge(issued, ownerId, purpose);
    }

    // Synthetic challenge issuance

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void issuesSyntheticRecoveryWithoutDelivery(OtpPurpose purpose) {
        var issued = issuer.issueSyntheticRecovery(
                purpose,
                POLICY
        );

        assertThat(issued).isNotNull();
        assertThat(issued.challengeReference()).isNotNull();
        assertThat(issued.delivery()).isNull();

        OtpChallenge stored = reload(
                issued.challengeReference()
        );

        assertThat(stored.isSynthetic()).isTrue();
        assertThat(stored.getUserAccount()).isNull();
        assertThat(stored.getTargetEmail()).isNull();
        assertThat(stored.getPurpose()).isEqualTo(purpose);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getCodeHash())
                .matches("[0-9a-f]{64}");

        assertThat(stored.getAttemptCount()).isZero();

        assertThat(stored.getExpiresAt())
                .isEqualTo(NOW.plus(POLICY.validityDuration()));

        assertThat(issued.expiresAt())
                .isEqualTo(stored.getExpiresAt());
    }

    // Active challenge protection

    @ParameterizedTest
    @EnumSource(
            value = OtpChallengeStatus.class,
            names = {"PENDING", "VERIFIED"}
    )
    void rejectsIssuanceWhenActiveChallengeExists(
            OtpChallengeStatus status
    ) {
        UserAccount owner = createOwner();

        OtpChallenge existing = seedChallenge(
                owner,
                status,
                NOW.plusSeconds(60)
        );

        assertThatThrownBy(() -> issuer.issueLogin(
                owner.getId(),
                EMAIL,
                POLICY
        )).isInstanceOf(IllegalStateException.class);

        assertThat(countChallenges(owner.getId())).isEqualTo(1);

        OtpChallenge unchanged = reload(
                existing.getChallengeReference()
        );

        assertThat(unchanged.getStatus()).isEqualTo(status);

        assertThat(unchanged.getCodeHash())
                .isEqualTo(existing.getCodeHash());
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpChallengeStatus.class,
            names = {"PENDING", "VERIFIED"}
    )
    void permitsIssuanceAtPreviousChallengeExpiryBoundary(
            OtpChallengeStatus status
    ) {
        UserAccount owner = createOwner();

        OtpChallenge previous = seedChallenge(
                owner,
                status,
                NOW
        );

        var issued = issuer.issueLogin(
                owner.getId(),
                EMAIL,
                POLICY
        );

        assertRealChallenge(
                issued,
                owner.getId(),
                OtpPurpose.LOGIN
        );

        assertThat(issued.challengeReference())
                .isNotEqualTo(previous.getChallengeReference());

        assertThat(countChallenges(owner.getId())).isEqualTo(2);
    }

    @Test
    void permitsIssuanceAfterPreviousChallengeConsumption() {
        UserAccount owner = createOwner();

        seedChallenge(
                owner,
                OtpChallengeStatus.CONSUMED,
                NOW.plusSeconds(60)
        );

        var issued = issuer.issueLogin(
                owner.getId(),
                EMAIL,
                POLICY
        );

        assertRealChallenge(
                issued,
                owner.getId(),
                OtpPurpose.LOGIN
        );

        assertThat(countChallenges(owner.getId())).isEqualTo(2);
    }

    @Test
    void permitsIndependentChallengeForDifferentPurpose() {
        UserAccount owner = createOwner();

        seedChallenge(
                owner,
                OtpChallengeStatus.PENDING,
                NOW.plusSeconds(60)
        );

        var issued = issuer.issueRecovery(
                owner.getId(),
                OtpPurpose.FORGOT_PASSWORD,
                EMAIL,
                POLICY
        );

        assertRealChallenge(
                issued,
                owner.getId(),
                OtpPurpose.FORGOT_PASSWORD
        );

        assertThat(countChallenges(owner.getId())).isEqualTo(2);
    }

    // Input and purpose validation

    @Test
    void rejectsMissingOrNonexistentOwner() {
        assertThatThrownBy(() -> issuer.issueLogin(
                null,
                EMAIL,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> issuer.issueLogin(
                UUID.randomUUID(),
                EMAIL,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            "not-an-email",
            "Name <customer@example.com>",
            "customer@example.com\r\nBcc: other@example.com"
    })
    void rejectsInvalidDeliveryDestination(String email) {
        UUID ownerId = createOwner().getId();

        assertThatThrownBy(() -> issuer.issueLogin(
                ownerId,
                email,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(countChallenges(ownerId)).isZero();
    }

    @Test
    void rejectsMissingEffectivePolicy() {
        UUID ownerId = createOwner().getId();

        assertThatThrownBy(() -> issuer.issueLogin(
                ownerId,
                EMAIL,
                null
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(countChallenges(ownerId)).isZero();
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(
            value = OtpPurpose.class,
            names = {
                    "LOGIN",
                    "REGISTER_CUSTOMER",
                    "UPI_TRANSFER"
            }
    )
    void rejectsUnsupportedRecoveryPurpose(OtpPurpose purpose) {
        UUID ownerId = createOwner().getId();

        assertThatThrownBy(() -> issuer.issueRecovery(
                ownerId,
                purpose,
                EMAIL,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> issuer.issueSyntheticRecovery(
                purpose,
                POLICY
        )).isInstanceOf(IllegalArgumentException.class);

        assertThat(countChallenges(ownerId)).isZero();
    }

    // Transaction boundaries

    @Test
    void rejectsStandaloneIssuanceInsideExistingTransaction() {
        UUID ownerId = createOwner().getId();

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        assertThatThrownBy(() ->
                transaction.executeWithoutResult(status ->
                        issuer.issueLogin(
                                ownerId,
                                EMAIL,
                                POLICY
                        )
                )
        ).isInstanceOf(IllegalTransactionStateException.class);

        assertThat(countChallenges(ownerId)).isZero();
    }

    // Concurrent issuance

    @Test
    void permitsOnlyOneConcurrentInitialIssuance()
            throws Exception {

        UUID ownerId = createOwner().getId();

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        ExecutorService executor =
                Executors.newFixedThreadPool(2);

        try {
            Future<Boolean> first = executor.submit(() ->
                    attemptConcurrentIssuance(
                            ownerId, ready, start
                    )
            );

            Future<Boolean> second = executor.submit(() ->
                    attemptConcurrentIssuance(
                            ownerId, ready, start
                    )
            );

            assertThat(ready.await(10, TimeUnit.SECONDS))
                    .isTrue();

            start.countDown();

            boolean firstSucceeded =
                    first.get(15, TimeUnit.SECONDS);

            boolean secondSucceeded =
                    second.get(15, TimeUnit.SECONDS);

            assertThat(firstSucceeded ^ secondSucceeded)
                    .isTrue();

            assertThat(countChallenges(ownerId))
                    .isEqualTo(1);

        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    // Sensitive-data protection

    @Test
    void deliveryStringRepresentationsRedactSensitiveData() {
        String code = "004729";

        var delivery = new OtpChallengeIssuer.Delivery(
                EMAIL,
                code
        );

        var issued = new OtpChallengeIssuer.IssuedChallenge(
                UUID.randomUUID(),
                NOW.plusSeconds(300),
                delivery
        );

        assertThat(delivery.toString())
                .doesNotContain(EMAIL, code);

        assertThat(issued.toString())
                .doesNotContain(EMAIL, code);
    }

    // Test helpers

    private void assertRealChallenge(
            OtpChallengeIssuer.IssuedChallenge issued,
            UUID ownerId,
            OtpPurpose purpose
    ) {
        assertThat(issued).isNotNull();
        assertThat(issued.challengeReference()).isNotNull();
        assertThat(issued.delivery()).isNotNull();

        String code = issued.delivery().code();

        assertThat(code).matches("[0-9]{6}");

        assertThat(issued.delivery().targetEmail())
                .isEqualTo(EMAIL);

        OtpChallenge stored = reload(
                issued.challengeReference()
        );

        assertThat(stored.getId())
                .isNotEqualTo(issued.challengeReference());

        assertThat(stored.getPurpose()).isEqualTo(purpose);
        assertThat(stored.isSynthetic()).isFalse();

        assertThat(stored.getTargetEmail()).isEqualTo(EMAIL);

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.PENDING);

        assertThat(stored.getAttemptCount()).isZero();
        assertThat(stored.getVerifiedAt()).isNull();
        assertThat(stored.getConsumedAt()).isNull();
        assertThat(stored.getContextPayload()).isNull();
        assertThat(stored.getRequestFingerprint()).isNull();
        assertThat(stored.getIdempotencyKey()).isNull();

        assertThat(stored.getCreatedAt()).isEqualTo(NOW);
        assertThat(stored.getUpdatedAt()).isEqualTo(NOW);

        assertThat(stored.getExpiresAt())
                .isEqualTo(NOW.plus(POLICY.validityDuration()));

        assertThat(issued.expiresAt())
                .isEqualTo(stored.getExpiresAt());

        assertThat(stored.getCodeHash())
                .matches("[0-9a-f]{64}")
                .isNotEqualTo(code);

        assertThat(hasher.matches(
                issued.challengeReference(),
                purpose,
                code,
                stored.getCodeHash()
        )).isTrue();

        UUID storedOwner = jdbcClient.sql("""
                SELECT user_account_id
                FROM otp_challenge
                WHERE challenge_reference = :reference
                """)
                .param("reference", issued.challengeReference())
                .query(UUID.class)
                .single();

        assertThat(storedOwner).isEqualTo(ownerId);
    }

    private UserAccount createOwner() {
        return userAccountRepository.saveAndFlush(
                UserAccount.create(
                        "otp-test-" + UUID.randomUUID(),
                        "test-password-hash",
                        UserRole.CUSTOMER,
                        NOW.minusSeconds(3600)
                )
        );
    }

    private OtpChallenge reload(UUID reference) {
        return repository.findByChallengeReference(reference)
                .orElseThrow();
    }

    private long countChallenges(UUID ownerId) {
        return jdbcClient.sql("""
                SELECT COUNT(*)
                FROM otp_challenge
                WHERE user_account_id = :ownerId
                """)
                .param("ownerId", ownerId)
                .query(Long.class)
                .single();
    }

    private OtpChallenge seedChallenge(
            UserAccount owner,
            OtpChallengeStatus status,
            Instant deadline
    ) {
        OtpChallenge challenge = OtpChallenge.create(
                UUID.randomUUID(),
                owner,
                OtpPurpose.LOGIN,
                EMAIL,
                null,
                "a".repeat(64),
                null,
                null,
                deadline,
                NOW.minusSeconds(120)
        );

        if (status != OtpChallengeStatus.PENDING) {
            challenge.markVerified(
                    NOW.minusSeconds(30),
                    deadline
            );
        }

        if (status == OtpChallengeStatus.CONSUMED) {
            challenge.markConsumed(
                    NOW.minusSeconds(10)
            );
        }

        return repository.saveAndFlush(challenge);
    }

    private boolean attemptConcurrentIssuance(
            UUID ownerId,
            CountDownLatch ready,
            CountDownLatch start
    ) throws InterruptedException {

        ready.countDown();

        if (!start.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError(
                    "Concurrent issuance start timed out"
            );
        }

        try {
            return issuer.issueLogin(
                    ownerId,
                    EMAIL,
                    POLICY
            ) != null;

        } catch (IllegalStateException exception) {
            return false;
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FixedClockConfig {

        @Bean
        @Primary
        Clock otpTestClock() {
            return Clock.fixed(NOW, ZoneOffset.UTC);
        }
    }
}