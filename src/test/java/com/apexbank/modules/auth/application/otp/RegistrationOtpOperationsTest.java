package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.application.registration.context.RegistrationContext;
import com.apexbank.modules.auth.application.challenge.OtpChallengeTiming;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.shared.exception.ApexBankException;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RegistrationOtpOperationsTest {

    private final OtpAbuseProtection abuseProtection =
            mock(OtpAbuseProtection.class);

    private final OtpPolicyResolver policyResolver =
            mock(OtpPolicyResolver.class);

    private final RegistrationOtpIssuer issuer =
            mock(RegistrationOtpIssuer.class);

    private final OtpChallengeConsumer consumer =
            mock(OtpChallengeConsumer.class);

    private final CustomerIdentityService customerIdentityService =
            mock(CustomerIdentityService.class);

    private final RegistrationOtpOperations operations =
            new RegistrationOtpOperations(
                    abuseProtection,
                    policyResolver,
                    issuer,
                    consumer,
                    customerIdentityService
            );

    @Test
    void issuanceExposesOnlySafeChallengeMetadata() {

        UUID reference = UUID.randomUUID();

        Instant expiry =
                Instant.parse("2026-01-01T10:05:00Z");

        Instant issuedAt = expiry.minusSeconds(300);
        var timing = new OtpChallengeTiming(6, issuedAt.plusSeconds(30), issuedAt, null, null);

        RegistrationContext registration =
                mock(RegistrationContext.class);

        OtpPolicy policy = new OtpPolicy(
                6,
                Duration.ofMinutes(5),
                5,
                Duration.ofMinutes(2),
                Duration.ofSeconds(30)
        );

        when(issuer.issueRegistration(registration, policy))
                .thenReturn(
                        new OtpChallengeIssuer.IssuedChallenge(
                                reference,
                                expiry,
                                new OtpChallengeIssuer.Delivery(
                                        "customer@example.com",
                                        "123456"
                                ),
                                true,
                                timing
                        )
                );

        var result = operations.issueRegistration(
                registration,
                policy
        );

        assertThat(result.challengeReference())
                .isEqualTo(reference);

        assertThat(result.expiresAt())
                .isEqualTo(expiry);

        assertThat(result.timing()).isEqualTo(timing);

        assertThat(result.toString())
                .doesNotContain(
                        "123456",
                        "customer@example.com"
                );

        assertThat(result.getClass().getRecordComponents())
                .extracting(component -> component.getName())
                .containsExactly(
                        "challengeReference",
                        "expiresAt",
                        "timing"
                );

        verify(issuer).issueRegistration(
                registration,
                policy
        );
    }

    @Test
    void invalidClientIpFailsBeforeAbuseProtection() {

        assertThatThrownBy(() ->
                operations.admitInitiation(null)
        )
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("OTP_CLIENT_IP_UNAVAILABLE");

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE
                                    );
                        }
                );

        assertThatThrownBy(() ->
                operations.admitCompletion(
                        UUID.randomUUID(),
                        "invalid-address"
                )
        )
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {
                            assertThat(exception.getErrorCode())
                                    .isEqualTo("OTP_CLIENT_IP_UNAVAILABLE");

                            assertThat(exception.getStatus())
                                    .isEqualTo(
                                            HttpStatus.SERVICE_UNAVAILABLE
                                    );
                        }
                );

        verifyNoInteractions(abuseProtection);
    }

    @ParameterizedTest
    @EnumSource(OtpChallengeConsumer.Rejection.class)
    void consumptionRejectionsPreserveSafeErrorContracts(
            OtpChallengeConsumer.Rejection reason
    ) {

        UUID reference = UUID.randomUUID();

        when(consumer.lockVerifiedRegistration(reference))
                .thenThrow(
                        new OtpChallengeConsumer
                                .ConsumptionRejectedException(reason)
                );

        assertThatThrownBy(() ->
                operations.lockVerifiedRegistrationContext(
                        reference
                )
        )
                .isInstanceOfSatisfying(
                        RegistrationOtpOperations
                                .ConsumptionRejectedException.class,
                        exception -> {

                            ApexBankException mapped =
                                    exception.toApplicationException();

                            String expectedCode = switch (reason) {

                                case INVALID_CHALLENGE,
                                     BINDING_MISMATCH ->
                                        "INVALID_CHALLENGE";

                                case CHALLENGE_EXPIRED ->
                                        "CHALLENGE_EXPIRED";

                                case ALREADY_CONSUMED ->
                                        "CHALLENGE_ALREADY_CONSUMED";
                            };

                            HttpStatus expectedStatus =
                                    switch (reason) {

                                        case INVALID_CHALLENGE,
                                             BINDING_MISMATCH ->
                                                HttpStatus.BAD_REQUEST;

                                        default ->
                                                HttpStatus.CONFLICT;
                                    };

                            String expectedMessage =
                                    switch (reason) {

                                        case INVALID_CHALLENGE,
                                             BINDING_MISMATCH ->
                                                "The OTP challenge is invalid.";

                                        case CHALLENGE_EXPIRED ->
                                                "The OTP challenge has expired.";

                                        case ALREADY_CONSUMED ->
                                                "The OTP challenge has already been consumed.";
                                    };

                            assertThat(mapped.getErrorCode())
                                    .isEqualTo(expectedCode);

                            assertThat(mapped.getStatus())
                                    .isEqualTo(expectedStatus);

                            assertThat(mapped.getMessage())
                                    .isEqualTo(expectedMessage);

                            assertThat(mapped.getDetails())
                                    .isNull();

                            assertThat(exception.getCause())
                                    .isNull();
                        }
                );

        verifyNoInteractions(customerIdentityService);
    }

    @Test
    void invalidPersistedContextProducesSanitizedError() {

        UUID reference = UUID.randomUUID();

        when(consumer.lockVerifiedRegistration(reference))
                .thenReturn(null);

        assertThatThrownBy(() ->
                operations.lockVerifiedRegistrationContext(
                        reference
                )
        )
                .isInstanceOfSatisfying(
                        ApexBankException.class,
                        exception -> {

                            assertThat(exception.getErrorCode())
                                    .isEqualTo("INVALID_CHALLENGE");

                            assertThat(exception.getStatus())
                                    .isEqualTo(HttpStatus.BAD_REQUEST);

                            assertThat(exception.getMessage())
                                    .isEqualTo(
                                            "The OTP challenge is invalid."
                                    );
                        }
                );
    }
}