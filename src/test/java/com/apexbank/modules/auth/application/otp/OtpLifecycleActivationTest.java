package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.recovery.delivery.RecoveredLoginIdDelivery;
import com.apexbank.modules.auth.infrastructure.persistence.recovery.RecoveredLoginIdDeliveryRepository;
import com.apexbank.modules.auth.application.registration.RegistrationTestAccess;
import com.apexbank.modules.auth.application.registration.RegistrationInitiationService;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.persistence.identity.UserAccountRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.shared.email.EmailSender;
import com.apexbank.shared.redis.RedisStringStore;
import com.apexbank.modules.auth.api.otp.OtpChallengeController;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.auth.api.security.OtpClientIpResolver;
import jakarta.persistence.EntityManager;
import jakarta.validation.Validator;
import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.NoSuchBeanDefinitionException;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.security.crypto.password.PasswordEncoder;
import java.io.PrintWriter;
import java.io.StringWriter;
import com.apexbank.modules.audit.application.AuditRecorder;


import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class OtpLifecycleActivationTest {

    private static final String ENABLED =
            "apexbank.auth.otp.enabled=true";

    private static final String DISABLED =
            "apexbank.auth.otp.enabled=false";

    private static final String VALID_KEY =
            "apexbank.auth.otp.hmac-key="
                    + "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=";

    private static final String INVALID_KEY =
            "apexbank.auth.otp.hmac-key=invalid-secret";

    private final WebApplicationContextRunner webRunner =
            new WebApplicationContextRunner()
                    .withUserConfiguration(
                            CryptoConfigurationImport.class,
                            OtpActiveCache.class,
                            OtpChallengeIssuer.class,
                            RegistrationOtpIssuer.class,
                            RecoveryOtpIssuer.class,
                            RecoveryPasswordReset.class,
                            CustomerEmailChangeOperations.class,
                            CustomerEmailChangeCompletion.class,
                            EmailChangeAccountAccess.class,
                            OtpChallengeRotator.class,
                            OtpIssuanceDelivery.class,
                            OtpChallengeVerifier.class,
                            OtpPolicyResolver.class,
                            LoginOtpPolicyResolver.class,
                            LoginOtpOperations.class,
                            OtpAbuseProtection.class,
                            OtpChallengeConsumer.class,
                            OtpChallengeApplicationService.class,
                            ChallengeApiConfigurationImport.class,
                            RegistrationOtpOperations.class,
                            RegistrationTestAccess.identityValidatorType(),
                            RegistrationInitiationService.class
                    );

    private final ApplicationContextRunner nonWebRunner =
            new ApplicationContextRunner()
                    .withUserConfiguration(
                            CryptoConfigurationImport.class,
                            OtpActiveCache.class,
                            OtpChallengeIssuer.class,
                            RegistrationOtpIssuer.class,
                            RecoveryOtpIssuer.class,
                            RecoveryPasswordReset.class,
                            CustomerEmailChangeOperations.class,
                            CustomerEmailChangeCompletion.class,
                            EmailChangeAccountAccess.class,
                            OtpChallengeRotator.class,
                            OtpIssuanceDelivery.class,
                            OtpChallengeVerifier.class,
                            OtpPolicyResolver.class,
                            LoginOtpPolicyResolver.class,
                            LoginOtpOperations.class,
                            OtpAbuseProtection.class,
                            OtpChallengeConsumer.class,
                            OtpChallengeApplicationService.class,
                            ChallengeApiConfigurationImport.class,
                            RegistrationOtpOperations.class,
                            RegistrationTestAccess.identityValidatorType(),
                            RegistrationInitiationService.class
                    );

    @Test
    void lifecycleServicesAreDisabledByDefault() {
        webRunner.run(context -> {
            assertThat(context).hasNotFailed();

            assertThat(context)
                    .doesNotHaveBean(OtpActiveCache.class)
                    .doesNotHaveBean(OtpChallengeIssuer.class)
                            .doesNotHaveBean(LoginOtpOperations.class)
                            .doesNotHaveBean(LoginOtpPolicyResolver.class)
                    .doesNotHaveBean(RegistrationOtpIssuer.class)
                    .doesNotHaveBean(RecoveryOtpIssuer.class)
                    .doesNotHaveBean(RecoveryPasswordReset.class)
                    .doesNotHaveBean(CustomerEmailChangeOperations.class)
                    .doesNotHaveBean(OtpChallengeRotator.class)
                    .doesNotHaveBean(OtpIssuanceDelivery.class)
                    .doesNotHaveBean(OtpChallengeVerifier.class)
                    .doesNotHaveBean(OtpChallengeConsumer.class)
                    .doesNotHaveBean(HmacOtpCodeHasher.class)
                    .doesNotHaveBean(SecureRandomOtpGenerator.class)
                    .doesNotHaveBean(OtpChallengeApplicationService.class)
                    .doesNotHaveBean(RegistrationOtpOperations.class)
                    .doesNotHaveBean(RegistrationTestAccess.identityValidatorType())
                    .doesNotHaveBean(RegistrationInitiationService.class)
                    .doesNotHaveBean(OtpChallengeController.class)
                    .doesNotHaveBean("otpClientIpResolver");
        });
    }

    @Test
    void disabledLifecycleDoesNotRequireDependenciesOrValidKey() {
        webRunner
                .withPropertyValues(DISABLED, INVALID_KEY)
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(OtpActiveCache.class)
                            .doesNotHaveBean(OtpChallengeIssuer.class)
                            .doesNotHaveBean(LoginOtpOperations.class)
                            .doesNotHaveBean(LoginOtpPolicyResolver.class)
                            .doesNotHaveBean(RegistrationOtpIssuer.class)
                            .doesNotHaveBean(RecoveryOtpIssuer.class)
                            .doesNotHaveBean(RecoveryPasswordReset.class)
                            .doesNotHaveBean(CustomerEmailChangeOperations.class)
                            .doesNotHaveBean(OtpChallengeRotator.class)
                            .doesNotHaveBean(OtpIssuanceDelivery.class)
                            .doesNotHaveBean(OtpChallengeVerifier.class)
                            .doesNotHaveBean(OtpChallengeConsumer.class)
                            .doesNotHaveBean(HmacOtpCodeHasher.class)
                            .doesNotHaveBean(SecureRandomOtpGenerator.class)
                            .doesNotHaveBean(OtpChallengeApplicationService.class)
                            .doesNotHaveBean(RegistrationOtpOperations.class)
                            .doesNotHaveBean(RegistrationTestAccess.identityValidatorType())
                            .doesNotHaveBean(RegistrationInitiationService.class)
                            .doesNotHaveBean(OtpChallengeController.class)
                            .doesNotHaveBean("otpClientIpResolver");
                });
    }

    @Test
    void nonWebContextDoesNotActivateLifecycle() {
        nonWebRunner
                .withPropertyValues(ENABLED, INVALID_KEY)
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .doesNotHaveBean(OtpActiveCache.class)
                            .doesNotHaveBean(OtpChallengeIssuer.class)
                            .doesNotHaveBean(LoginOtpOperations.class)
                            .doesNotHaveBean(LoginOtpPolicyResolver.class)
                            .doesNotHaveBean(RegistrationOtpIssuer.class)
                            .doesNotHaveBean(RecoveryOtpIssuer.class)
                            .doesNotHaveBean(RecoveryPasswordReset.class)
                            .doesNotHaveBean(CustomerEmailChangeOperations.class)
                            .doesNotHaveBean(OtpChallengeRotator.class)
                            .doesNotHaveBean(OtpIssuanceDelivery.class)
                            .doesNotHaveBean(OtpChallengeVerifier.class)
                            .doesNotHaveBean(OtpChallengeConsumer.class)
                            .doesNotHaveBean(HmacOtpCodeHasher.class)
                            .doesNotHaveBean(SecureRandomOtpGenerator.class)
                            .doesNotHaveBean(OtpChallengeApplicationService.class)
                            .doesNotHaveBean(RegistrationOtpOperations.class)
                            .doesNotHaveBean(RegistrationTestAccess.identityValidatorType())
                            .doesNotHaveBean(RegistrationInitiationService.class)
                            .doesNotHaveBean(OtpChallengeController.class)
                            .doesNotHaveBean("otpClientIpResolver");
                });
    }

    @Test
    void enabledLifecycleRegistersAllRequiredServices() {
        withDependencies(webRunner)
                .withPropertyValues(ENABLED, VALID_KEY)
                .run(context -> {
                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .hasSingleBean(OtpActiveCache.class)
                            .hasSingleBean(OtpChallengeIssuer.class)
                            .hasSingleBean(LoginOtpOperations.class)
                            .hasSingleBean(LoginOtpPolicyResolver.class)
                            .hasSingleBean(RegistrationOtpIssuer.class)
                            .hasSingleBean(RecoveryOtpIssuer.class)
                            .hasSingleBean(RecoveryPasswordReset.class)
                            .hasSingleBean(CustomerEmailChangeOperations.class)
                            .hasSingleBean(CustomerEmailChangeCompletion.class)
                            .hasSingleBean(EmailChangeAccountAccess.class)
                            .hasSingleBean(RecoveredLoginIdDelivery.class)
                            .hasSingleBean(OtpChallengeRotator.class)
                            .hasSingleBean(OtpIssuanceDelivery.class)
                            .hasSingleBean(OtpChallengeVerifier.class)
                            .hasSingleBean(OtpChallengeConsumer.class)
                            .hasSingleBean(HmacOtpCodeHasher.class)
                            .hasSingleBean(SecureRandomOtpGenerator.class)
                            .hasSingleBean(OtpChallengeApplicationService.class)
                            .hasSingleBean(OtpChallengeController.class)
                            .hasBean("otpClientIpResolver")
                            .hasSingleBean(RegistrationOtpOperations.class)
                            .hasSingleBean(RegistrationTestAccess.identityValidatorType())
                            .hasSingleBean(RegistrationInitiationService.class);
                });
    }

    @Test
    void enabledLifecycleRejectsMissingHmacKey() {
        withDependencies(webRunner)
                .withPropertyValues(ENABLED)
                .run(context -> {
                    assertThat(context).hasFailed();

                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(
                                    IllegalArgumentException.class
                            )
                            .hasStackTraceContaining(
                                    "Invalid OTP HMAC secret key"
                            );
                });
    }

    @Test
    void enabledLifecycleRejectsInvalidHmacKey() {
        withDependencies(webRunner)
                .withPropertyValues(ENABLED, INVALID_KEY)
                .run(context -> {
                    assertThat(context).hasFailed();

                    Throwable failure =
                            context.getStartupFailure();

                    assertThat(failure)
                            .hasRootCauseInstanceOf(
                                    IllegalArgumentException.class
                            )
                            .hasStackTraceContaining(
                                    "Invalid OTP HMAC secret key"
                            );

                    StringWriter stackTrace =
                            new StringWriter();

                    failure.printStackTrace(
                            new PrintWriter(stackTrace)
                    );

                    assertThat(stackTrace.toString())
                            .doesNotContain("invalid-secret");
                });
    }

    @Test
    void enabledLifecycleRejectsMissingRequiredDependencies() {
        webRunner
                .withPropertyValues(ENABLED, VALID_KEY)
                .run(context -> {
                    assertThat(context).hasFailed();

                    assertThat(context.getStartupFailure())
                            .hasRootCauseInstanceOf(
                                    NoSuchBeanDefinitionException.class
                            );
                });
    }

    private WebApplicationContextRunner withDependencies(
            WebApplicationContextRunner runner
    ) {
        return runner
                .withUserConfiguration(RecoveredLoginIdDelivery.class)
                .withBean(RecoveredLoginIdDeliveryRepository.class,
                        () -> mock(RecoveredLoginIdDeliveryRepository.class))
                .withBean(
                        com.apexbank.modules.configuration.application.BankConfigurationService.class,
                        () -> mock(com.apexbank.modules.configuration.application.BankConfigurationService.class)
                )
                .withBean(
                        com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.class,
                        () -> mock(com.apexbank.modules.auth.infrastructure.security.ratelimit.OtpRateLimiter.class)
                )
                .withBean(
                        OtpChallengeRepository.class,
                        () -> mock(OtpChallengeRepository.class)
                )
                .withBean(
                        UserAccountRepository.class,
                        () -> mock(UserAccountRepository.class)
                )
                .withBean(
                        com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.class,
                        () -> mock(com.apexbank.modules.auth.application.identity.AuthenticationEmailResolver.class)
                )
                .withBean(
                        CustomerIdentityService.class,
                        () -> mock(CustomerIdentityService.class)
                )
                .withBean(
                        EntityManager.class,
                        () -> mock(EntityManager.class)
                )
                .withBean(
                        Validator.class,
                        () -> mock(Validator.class)
                )
                .withBean(
                        PlatformTransactionManager.class,
                        () -> mock(PlatformTransactionManager.class)
                )
                .withBean(
                        Clock.class,
                        Clock::systemUTC
                )
                .withBean(
                        AuditRecorder.class,
                        () -> mock(AuditRecorder.class)
                )
                .withBean(
                        EmailSender.class,
                        () -> mock(EmailSender.class)
                )
                .withBean(
                        RedisStringStore.class,
                        () -> mock(RedisStringStore.class)
                )
                .withBean(
                        PasswordEncoder.class,
                        () -> mock(PasswordEncoder.class)
                );
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(
            basePackages =
                    "com.apexbank.modules.auth.infrastructure.security.otp",
            useDefaultFilters = false,
            includeFilters = @ComponentScan.Filter(
                    type = FilterType.REGEX,
                    pattern = "com\\.apexbank\\.modules\\.auth"
                            + "\\.infrastructure\\.security\\.otp"
                            + "\\.OtpCryptoConfig"
            )
    )
    static class CryptoConfigurationImport {
    }

    @TestConfiguration(proxyBeanMethods = false)
    @ComponentScan(
            basePackageClasses = {
                    OtpChallengeController.class,
                    OtpClientIpResolver.class
            }
    )
    static class ChallengeApiConfigurationImport {
    }
}
