package com.apexbank.modules.auth.application.otp;

import com.apexbank.TestcontainersConfiguration;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.domain.identity.UserAccount;
import com.apexbank.modules.auth.domain.identity.UserRole;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.redis.RedisStringStore;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Import({
        TestcontainersConfiguration.class,
        OtpLifecycleAuditIntegrationTest.FixedClockConfig.class
})
@ActiveProfiles("test")
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpLifecycleAuditIntegrationTest {

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver loginEmailResolver;

    @org.junit.jupiter.api.BeforeEach
    void configureLoginDestinationFixture() {
        org.mockito.Mockito.when(loginEmailResolver.resolve(org.mockito.ArgumentMatchers.any()))
                .thenReturn(java.util.Optional.of(EMAIL));
    }


    @org.junit.jupiter.api.BeforeEach
    void configureRecoveryBinding() {
        org.mockito.Mockito.doAnswer(invocation ->
                OtpIssuanceTestSupport.digest(
                        invocation.getArgument(0, String.class))
        ).when(verificationRateLimiter)
                .recoveryIdentityDigest(
                        org.mockito.ArgumentMatchers.anyString());
    }


    private static final OtpRequestContext REQUEST_CONTEXT =
            new OtpRequestContext("192.0.2.10");

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private OtpPolicyResolver verificationPolicyResolver;

    @org.springframework.test.context.bean.override.mockito.MockitoBean
    private com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter
            verificationRateLimiter;

    @org.junit.jupiter.api.BeforeEach
    void configureVerificationDependencies() {
        org.mockito.Mockito.doReturn(POLICY)
                .when(verificationPolicyResolver).resolve();
    }


    private static final Instant NOW =
            Instant.parse("2026-12-02T10:00:00Z");

    private static final String EMAIL =
            "customer@example.com";

    private static final String CODE = "004729";

    private static final String FINGERPRINT =
            "test-registration-fingerprint";

    private static final String IDEMPOTENCY_KEY =
            "test-registration-key";

    private static final OtpPolicy POLICY =
            new OtpPolicy(
                    6,
                    Duration.ofMinutes(5),
                    2,
                    Duration.ofMinutes(2),
                    Duration.ofSeconds(60)
            );

    @Autowired
    private OtpChallengeIssuer issuer;

    @Autowired
    private RecoveryOtpIssuer recoveryIssuer;

    @Autowired
    private OtpChallengeVerifier verifier;

    @Autowired
    private OtpChallengeConsumer consumer;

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

    @MockitoBean
    private EmailSender emailSender;

    @MockitoBean
    private RedisStringStore redisStringStore;

    // Issuance audit

    @Test
    void recordsLoginIssuanceAudit() {
        UserAccount owner = createOwner();

        OtpChallengeIssuer.IssuedChallenge issued =
                issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT
                );

        assertAudit(
                reload(issued.challengeReference()),
                "OTP_CHALLENGE_ISSUED"
        );
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void recordsRealRecoveryIssuanceAudit(
            OtpPurpose purpose
    ) {
        UserAccount owner = createOwner();

        OtpChallengeIssuer.IssuedChallenge issued =
                recoveryIssuer.issueRecovery(
                        owner.getId(),
                        purpose,
                        EMAIL,
                        OtpIssuanceTestSupport.identifier(owner.getId(), purpose),
                        REQUEST_CONTEXT
                );

        assertAudit(
                reload(issued.challengeReference()),
                "OTP_CHALLENGE_ISSUED"
        );
    }

    @ParameterizedTest
    @EnumSource(
            value = OtpPurpose.class,
            names = {"FORGOT_USER_ID", "FORGOT_PASSWORD"}
    )
    void recordsSyntheticIssuanceWithoutDistinctAuditMarker(
            OtpPurpose purpose
    ) {
        OtpChallengeIssuer.IssuedChallenge issued =
                recoveryIssuer.issueSyntheticRecovery(
                        purpose,
                        OtpIssuanceTestSupport.identifier(null, purpose),
                        REQUEST_CONTEXT
                );

        OtpChallenge challenge =
                reload(issued.challengeReference());

        assertThat(challenge.isSynthetic()).isTrue();

        assertAudit(
                challenge,
                "OTP_CHALLENGE_ISSUED"
        );
    }

    // Verification audit

    @Test
    void recordsSuccessfulVerificationAudit() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                false
        );

        assertThat(verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.VERIFIED
        );

        assertThat(reload(challenge.getChallengeReference())
                .getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertAudit(
                challenge,
                "OTP_CHALLENGE_VERIFIED"
        );
    }

    @Test
    void recordsOneAuditEventPerPersistedFailedAttempt() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                false
        );

        assertThat(verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                "123456",
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_OTP
        );

        assertThat(verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                null,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_OTP
        );

        // An exhausted challenge must not record
        // another failed attempt or verification event.
        assertThat(verifier.verifyOwned(
                owner.getId(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.OTP_ATTEMPTS_EXCEEDED
        );

        assertThat(reload(challenge.getChallengeReference())
                .getAttemptCount())
                .isEqualTo(2);

        assertAudit(
                challenge,
                "OTP_VERIFICATION_FAILED",
                "OTP_VERIFICATION_FAILED"
        );
    }

    @Test
    void recordsSyntheticVerificationFailureWithoutDistinctMarker() {
        OtpChallenge challenge = seed(
                null,
                OtpPurpose.FORGOT_PASSWORD,
                false
        );

        // This fixture deliberately has a matching HMAC,
        // but its synthetic state must prevent success.
        assertThat(verifier.verifyPublicRecovery(
                challenge.getChallengeReference(),
                OtpPurpose.FORGOT_PASSWORD,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_OTP
        );

        assertThat(reload(challenge.getChallengeReference())
                .getAttemptCount())
                .isEqualTo(1);

        assertAudit(
                challenge,
                "OTP_VERIFICATION_FAILED"
        );
    }

    @Test
    void unauthorizedVerificationDoesNotRecordLifecycleTransition() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                false
        );

        assertThat(verifier.verifyOwned(
                UUID.randomUUID(),
                challenge.getChallengeReference(),
                OtpPurpose.LOGIN,
                CODE,
                REQUEST_CONTEXT
        )).isEqualTo(
                OtpVerificationOutcome.INVALID_CHALLENGE
        );

        assertThat(reload(challenge.getChallengeReference())
                .getAttemptCount())
                .isZero();

        assertAudit(challenge);
    }

    // Consumption audit

    @Test
    void recordsSuccessfulConsumptionAudit() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                true
        );

        inTransaction(() ->
                consumer.consumeLogin(
                        owner.getId(),
                        challenge.getChallengeReference()
                )
        );

        assertThat(reload(challenge.getChallengeReference())
                .getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertAudit(
                challenge,
                "OTP_CHALLENGE_CONSUMED"
        );
    }

    @Test
    void recordsRegistrationConsumptionWithoutSensitiveContext() {
        OtpChallenge challenge = seed(
                null,
                OtpPurpose.REGISTER_CUSTOMER,
                true
        );

        inTransaction(() ->
                consumer.consumeBoundRegistration(
                        challenge.getChallengeReference(),
                        FINGERPRINT,
                        IDEMPOTENCY_KEY
                )
        );

        OtpChallenge stored =
                reload(challenge.getChallengeReference());

        assertThat(stored.getStatus())
                .isEqualTo(OtpChallengeStatus.CONSUMED);

        assertThat(stored.getContextPayload()).isNull();

        assertAudit(
                challenge,
                "OTP_CHALLENGE_CONSUMED"
        );
    }

    @Test
    void rollsBackConsumptionAuditAndProtectedWriteTogether() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                true
        );

        String protectedLoginId =
                "otp-audit-write-" + UUID.randomUUID();

        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        transaction.executeWithoutResult(status -> {

            consumer.consumeLogin(
                    owner.getId(),
                    challenge.getChallengeReference()
            );

            userAccountRepository.saveAndFlush(
                    UserAccount.create(
                            protectedLoginId,
                            "test-password-hash",
                            UserRole.CUSTOMER,
                            NOW
                    )
            );

            // Both writes and the audit event must exist
            // within the uncommitted transaction.
            assertAudit(
                    challenge,
                    "OTP_CHALLENGE_CONSUMED"
            );

            assertThat(
                    userAccountRepository.existsByLoginId(
                            protectedLoginId
                    )
            ).isTrue();

            status.setRollbackOnly();
        });

        assertThat(reload(challenge.getChallengeReference())
                .getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(
                userAccountRepository.existsByLoginId(
                        protectedLoginId
                )
        ).isFalse();

        // The audit event must roll back as well.
        assertAudit(challenge);
    }

    @Test
    void rejectedConsumptionDoesNotRecordSuccessAudit() {
        UserAccount owner = createOwner();

        OtpChallenge challenge = seed(
                owner,
                OtpPurpose.LOGIN,
                true
        );

        assertThatThrownBy(() ->
                inTransaction(() ->
                        consumer.consumeLogin(
                                UUID.randomUUID(),
                                challenge.getChallengeReference()
                        )
                )
        ).isInstanceOfSatisfying(
                OtpChallengeConsumer
                        .ConsumptionRejectedException.class,
                exception -> assertThat(exception.reason())
                        .isEqualTo(
                                OtpChallengeConsumer
                                        .Rejection.INVALID_CHALLENGE
                        )
        );

        assertThat(reload(challenge.getChallengeReference())
                .getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertAudit(challenge);
    }

    // Test helpers

    private void assertAudit(
            OtpChallenge challenge,
            String... expectedActions
    ) {
        String entityId = challenge.getId().toString();

        assertThat(jdbcClient.sql("""
                SELECT action
                FROM audit_log
                WHERE entity_id = :entityId
                """)
                .param("entityId", entityId)
                .query(String.class)
                .list())
                .containsExactlyInAnyOrder(expectedActions);

        long safeRecords = jdbcClient.sql("""
                SELECT COUNT(*)
                FROM audit_log
                WHERE entity_id = :entityId
                  AND entity_type = 'OTP_CHALLENGE'
                  AND user_account_id IS NULL
                  AND actor_role IS NULL
                  AND branch_id IS NULL
                  AND old_state IS NULL
                  AND new_state IS NULL
                  AND reason IS NULL
                """)
                .param("entityId", entityId)
                .query(Long.class)
                .single();

        assertThat(safeRecords)
                .isEqualTo(expectedActions.length);
    }

    private void inTransaction(Runnable operation) {
        TransactionTemplate transaction =
                new TransactionTemplate(transactionManager);

        transaction.executeWithoutResult(
                status -> operation.run()
        );
    }

    private UserAccount createOwner() {
        return userAccountRepository.saveAndFlush(
                UserAccount.create(
                        "otp-audit-" + UUID.randomUUID(),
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

    private OtpChallenge seed(
            UserAccount owner,
            OtpPurpose purpose,
            boolean verified
    ) {
        UUID reference = UUID.randomUUID();

        boolean registration =
                purpose == OtpPurpose.REGISTER_CUSTOMER;

        Map<String, Object> context = registration
                ? Map.of(
                "loginId", "pending-customer",
                "passwordHash", "test-password-hash"
        )
                : (purpose == OtpPurpose.FORGOT_USER_ID
                || purpose == OtpPurpose.FORGOT_PASSWORD)
                ? java.util.Map.of("recoveryIdentityDigest", "a".repeat(64),
                        "recoveryRateLimitDigest", "b".repeat(64))
                : purpose == OtpPurpose.LOGIN ? LoginChallengeState.context(owner) : null;

        String targetEmail =
                owner == null && !registration
                        ? null
                        : EMAIL;

        OtpChallenge challenge = OtpChallenge.create(
                reference,
                owner,
                purpose,
                targetEmail,
                context,
                hasher.hash(reference, purpose, CODE),
                registration ? FINGERPRINT : null,
                registration ? IDEMPOTENCY_KEY : null,
                NOW.plusSeconds(300),
                NOW.minusSeconds(60)
        );

        if (verified) {
            challenge.markVerified(
                    NOW.minusSeconds(20),
                    NOW.plusSeconds(120)
            );
        }

        return repository.saveAndFlush(challenge);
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