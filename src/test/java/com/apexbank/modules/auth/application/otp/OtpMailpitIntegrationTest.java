package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.registration.RegistrationInput;
import com.apexbank.modules.auth.application.registration.RegistrationInitiationService;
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
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.shared.redis.RedisStringStore;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Address;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService.Profile;

import jakarta.mail.Message;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.time.LocalDate;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;

@Testcontainers
@SpringBootTest(properties = {
        "apexbank.auth.otp.enabled=true",
        "apexbank.auth.otp.hmac-key="
                + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8="
})
@ActiveProfiles("test")
@Import({
        TestcontainersConfiguration.class,
        OtpMailpitIntegrationTest.OtpTestConfig.class
})
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class OtpMailpitIntegrationTest {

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


    private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
    private static final String EMAIL = "customer@example.com";
    private static final String CODE = "004729";
    private static final String REPLACEMENT = "835162";
    private static final OtpPolicy POLICY = new OtpPolicy(
            6, Duration.ofMinutes(5), 3, Duration.ofMinutes(2), Duration.ofSeconds(60)
    );

    @Container
    static final GenericContainer<?> MAILPIT = new GenericContainer<>(
            DockerImageName.parse("axllent/mailpit:v1.33.1")
    ).withExposedPorts(1025, 8025)
            .waitingFor(Wait.forHttp("/readyz").forPort(8025).forStatusCode(200))
            .withStartupTimeout(Duration.ofSeconds(60));

    @DynamicPropertySource
    static void smtpProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.mail.host", MAILPIT::getHost);
        registry.add("spring.mail.port", () -> MAILPIT.getMappedPort(1025));
    }

    @Autowired private OtpChallengeIssuer issuer;
    @Autowired private OtpChallengeVerifier verifier;
    @Autowired private OtpChallengeConsumer consumer;
    @Autowired private OtpChallengeRepository repository;
    @Autowired private UserAccountRepository userAccountRepository;
    @Autowired private HmacOtpCodeHasher hasher;
    @Autowired private RedisStringStore redisStringStore;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private TestClock clock;
    @MockitoSpyBean private SecureRandomOtpGenerator generator;

    @Autowired
    private RegistrationInitiationService registrationInitiation;

    @Autowired
    private OtpChallengeApplicationService challengeApplicationService;

    @org.junit.jupiter.api.BeforeEach
    void resetClock() {
        clock.time.set(NOW);
    }

    @Test
    void deliversInitialAndReplacementOtpThroughRealSmtpAndCompletesLifecycle() throws Exception {
        UserAccount owner = userAccountRepository.saveAndFlush(UserAccount.create(
                "otp-mail-" + UUID.randomUUID(), "test-password-hash",
                UserRole.CUSTOMER, NOW.minusSeconds(3600)
        ));
        doReturn(CODE, REPLACEMENT).when(generator).generate(POLICY.length());

        var initial = issuer.issueLogin(
                OtpIssuanceTestSupport.evidence(userAccountRepository, owner.getId()),
                REQUEST_CONTEXT);
        UUID reference = initial.challengeReference();
        OtpChallenge first = reload(reference);
        assertThat(first.getCodeHash()).isEqualTo(hasher.hash(reference, OtpPurpose.LOGIN, CODE));
        assertThat(first.getStatus()).isEqualTo(OtpChallengeStatus.PENDING);
        assertCached(first);
        assertMailpitMessage(CODE, REPLACEMENT);

        clock.advance(POLICY.resendCooldown());
        var replacement = issuer.resendLogin(owner.getId(), reference, REQUEST_CONTEXT);
        assertThat(replacement.challengeReference()).isEqualTo(reference);
        assertThat(replacement.expiresAt()).isEqualTo(initial.expiresAt());
        OtpChallenge rotated = reload(reference);
        assertThat(rotated.getCodeHash()).isEqualTo(hasher.hash(reference, OtpPurpose.LOGIN, REPLACEMENT))
                .isNotEqualTo(first.getCodeHash());
        assertCached(rotated);
        assertMailpitMessage(REPLACEMENT, CODE);

        assertThat(verifier.verifyOwned(owner.getId(), reference, OtpPurpose.LOGIN, CODE, REQUEST_CONTEXT))
                .isEqualTo(OtpVerificationOutcome.INVALID_OTP);
        assertThat(verifier.verifyOwned(owner.getId(), reference, OtpPurpose.LOGIN, REPLACEMENT, REQUEST_CONTEXT))
                .isEqualTo(OtpVerificationOutcome.VERIFIED);
        assertThat(redisStringStore.get(key(reference))).isEmpty();
        assertThat(reload(reference).getAttemptCount()).isEqualTo(1);

        new TransactionTemplate(transactionManager).executeWithoutResult(status ->
                consumer.consumeLogin(owner.getId(), reference));
        assertThat(reload(reference).getStatus()).isEqualTo(OtpChallengeStatus.CONSUMED);
        assertThat(verifier.verifyOwned(owner.getId(), reference, OtpPurpose.LOGIN, REPLACEMENT, REQUEST_CONTEXT))
                .isEqualTo(OtpVerificationOutcome.INVALID_CHALLENGE);
    }

    @Test
    void deliversRegistrationAndReplacementOtpThroughRealSmtp()
            throws Exception {

        String registrationCode = "629148";

        String replacementCode = "371824";

        doReturn(registrationCode, replacementCode)
                .when(generator).generate(POLICY.length());

        RegistrationInput input = new RegistrationInput(
                "registration-mail-" + UUID.randomUUID(),
                "test registration password",
                new Profile(
                        "Example Customer",
                        LocalDate.of(2000, 1, 15),
                        EMAIL,
                        "9876543210",
                        new Address(
                                "Example Road",
                                null,
                                "Bengaluru",
                                "Karnataka",
                                "560001",
                                "IN"
                        ),
                        null
                )
        );

        var initial = registrationInitiation.initiate(
                input,
                REQUEST_CONTEXT.clientIp()
        );

        UUID reference = initial.challengeId();

        OtpChallenge before = reload(reference);

        assertThat(before.getCodeHash())
                .isEqualTo(hasher.hash(
                        reference,
                        OtpPurpose.REGISTER_CUSTOMER,
                        registrationCode
                ));

        assertCached(before);

        assertMailpitMessage(
                registrationCode,
                replacementCode
        );

        clock.advance(POLICY.resendCooldown());

        var replacement = challengeApplicationService.resend(
                reference,
                REQUEST_CONTEXT.clientIp()
        );

        assertThat(replacement.challengeId())
                .isEqualTo(reference);

        assertThat(replacement.expiresAt())
                .isEqualTo(initial.expiresAt());

        OtpChallenge after = reload(reference);

        assertThat(after.getCodeHash())
                .isEqualTo(hasher.hash(
                        reference,
                        OtpPurpose.REGISTER_CUSTOMER,
                        replacementCode
                ));

        assertThat(after.getContextPayload())
                .isEqualTo(before.getContextPayload());

        assertThat(after.getRequestFingerprint())
                .isEqualTo(before.getRequestFingerprint());

        assertCached(after);

        assertMailpitMessage(
                replacementCode,
                registrationCode
        );

        var verified = challengeApplicationService.verify(
                reference,
                replacementCode,
                REQUEST_CONTEXT.clientIp()
        );

        assertThat(verified.status()).isEqualTo("VERIFIED");

        assertThat(reload(reference).getStatus())
                .isEqualTo(OtpChallengeStatus.VERIFIED);

        assertThat(reload(reference).getContextPayload())
                .isNotNull();

        assertThat(reload(reference).getUserAccount())
                .isNull();
    }

    private OtpChallenge reload(UUID reference) {
        return repository.findByChallengeReference(reference).orElseThrow();
    }

    private static String key(UUID reference) {
        return "apexbank:otp:active:" + reference;
    }

    private void assertCached(OtpChallenge challenge) {
        assertThat(redisStringStore.get(key(challenge.getChallengeReference())))
                .contains(challenge.getLastCodeIssuedAt() + "|" + challenge.getCodeHash());
    }

    private void assertMailpitMessage(String expectedCode, String otherCode) throws Exception {
        URI messageUri = new URI("http", null, MAILPIT.getHost(), MAILPIT.getMappedPort(8025),
                "/api/v1/message/latest/raw", null, null);
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
            long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
            do {
                HttpResponse<byte[]> response = client.send(
                        HttpRequest.newBuilder(messageUri).timeout(Duration.ofSeconds(5)).GET().build(),
                        HttpResponse.BodyHandlers.ofByteArray());
                if (response.statusCode() == 200) {
                    MimeMessage message = new MimeMessage(Session.getInstance(new Properties()),
                            new ByteArrayInputStream(response.body()));
                    assertThat(message.isMimeType("text/plain")).isTrue();
                    String body = (String) message.getContent();
                    if (body.contains(expectedCode)) {
                        assertThat(message.getRecipients(Message.RecipientType.TO)).hasSize(1);
                        assertThat(message.getRecipients(Message.RecipientType.TO)[0].toString())
                                .isEqualTo(EMAIL);
                        assertThat(message.getSubject()).isNotBlank().doesNotContain(expectedCode);
                        assertThat(body).doesNotContain(otherCode);
                        return;
                    }
                }
                Thread.sleep(50);
            } while (System.nanoTime() - deadline < 0);
            throw new AssertionError("Expected OTP email was not received by isolated Mailpit");
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class OtpTestConfig {
        @Bean
        @ServiceConnection(name = "redis")
        GenericContainer<?> redisContainer() {
            return new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
                    .withExposedPorts(6379);
        }

        @Bean
        @Primary
        TestClock otpTestClock() {
            return new TestClock(new AtomicReference<>(NOW), ZoneOffset.UTC);
        }
    }

    static final class TestClock extends Clock {
        private final AtomicReference<Instant> time;
        private final ZoneId zone;

        TestClock(AtomicReference<Instant> time, ZoneId zone) {
            this.time = time;
            this.zone = zone;
        }

        void advance(Duration duration) {
            time.updateAndGet(current -> current.plus(duration));
        }

        @Override public ZoneId getZone() { return zone; }
        @Override public Clock withZone(ZoneId zone) { return new TestClock(time, zone); }
        @Override public Instant instant() { return time.get(); }
    }
}
