package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.audit.application.AuditRecorder;
import com.apexbank.modules.auth.domain.otp.OtpChallenge;
import com.apexbank.modules.auth.domain.otp.OtpChallengeStatus;
import com.apexbank.modules.auth.domain.otp.OtpPolicy;
import com.apexbank.modules.auth.domain.otp.OtpPurpose;
import com.apexbank.modules.auth.infrastructure.persistence.otp.OtpChallengeRepository;
import com.apexbank.modules.auth.infrastructure.security.otp.HmacOtpCodeHasher;
import com.apexbank.modules.auth.infrastructure.security.otp.SecureRandomOtpGenerator;
import com.apexbank.shared.exception.ApexBankException;

import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class OtpChallengeRotatorTest {

    private static final String EMAIL = "customer@example.com";
    private static final String CODE = "004729";
    private static final String HASH = "existing-verifier";
    private static final Instant ISSUED = Instant.parse("2026-12-07T10:00:00Z");
    private static final Instant BEFORE_COOLDOWN = ISSUED.plusSeconds(59);
    private static final Instant AFTER_COOLDOWN = ISSUED.plusSeconds(60);
    private static final UUID REFERENCE = UUID.randomUUID();

    private static final OtpPolicy POLICY = new OtpPolicy(
            6, Duration.ofMinutes(5), 3,
            Duration.ofMinutes(2), Duration.ofSeconds(60)
    );

    private final OtpChallengeRepository repository = mock(OtpChallengeRepository.class);
    private final SecureRandomOtpGenerator generator = mock(SecureRandomOtpGenerator.class);
    private final HmacOtpCodeHasher hasher = mock(HmacOtpCodeHasher.class);
    private final AuditRecorder auditRecorder = mock(AuditRecorder.class);

    private final OtpChallengeRotator rotator = new OtpChallengeRotator(
            repository, generator, hasher, auditRecorder
    );

    @Test
    void realChallengeWithinCooldownIsReusedWithoutSideEffects() {
        var challenge = realChallenge();
        var result = rotator.reuseOrRotateRealChallenge(
                challenge, EMAIL, POLICY, BEFORE_COOLDOWN, null
        );
        assertReused(result);
        assertNoMutation(challenge);
        verifyNoInteractions(generator, hasher);
    }

    @Test
    void syntheticChallengeWithinCooldownIsReusedWithoutSideEffects() {
        var challenge = syntheticChallenge();
        var result = rotator.reuseOrRotateRecoveryWithoutDelivery(
                challenge, POLICY, BEFORE_COOLDOWN, null
        );
        assertReused(result);
        assertNoMutation(challenge);
        verifyNoInteractions(generator, hasher);
    }

    @Test
    void realRotationRequiresAuthorizedReferenceAtCooldownBoundary() {
        var challenge = realChallenge();
        assertThatThrownBy(() -> rotator.reuseOrRotateRealChallenge(
                challenge, EMAIL, POLICY, AFTER_COOLDOWN, null
        )).isInstanceOfSatisfying(ApexBankException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo("OTP_ISSUANCE_RETRY_REQUIRED");
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(exception.getMessage()).isEqualTo("The OTP challenge changed. Please retry the request.");
        });
        assertNoMutation(challenge);
        verifyNoInteractions(generator, hasher);
    }

    @Test
    void syntheticRotationRequiresAuthorizedReferenceAtCooldownBoundary() {
        var challenge = syntheticChallenge();
        assertThatThrownBy(() -> rotator.reuseOrRotateRecoveryWithoutDelivery(
                challenge, POLICY, AFTER_COOLDOWN, UUID.randomUUID()
        )).isInstanceOfSatisfying(ApexBankException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo("OTP_ISSUANCE_RETRY_REQUIRED");
            assertThat(exception.getStatus()).isEqualTo(HttpStatus.CONFLICT);
            assertThat(exception.getMessage()).isEqualTo("The OTP challenge changed. Please retry the request.");
        });
        assertNoMutation(challenge);
        verifyNoInteractions(generator, hasher);
    }

    @Test
    void realRotationExhaustionDoesNotMutateOrPersistChallenge() {
        var challenge = realChallenge();
        when(challenge.getCodeHash()).thenReturn(HASH);
        when(challenge.getPurpose()).thenReturn(OtpPurpose.REGISTER_CUSTOMER);
        when(generator.generate(6)).thenReturn(CODE);
        when(hasher.hash(REFERENCE, OtpPurpose.REGISTER_CUSTOMER, CODE)).thenReturn(HASH);

        assertThatThrownBy(() -> rotator.reuseOrRotateRealChallenge(
                challenge, EMAIL, POLICY, AFTER_COOLDOWN, REFERENCE
        )).isInstanceOf(IllegalStateException.class)
                .hasMessage("Unable to generate a distinct OTP replacement");

        verify(generator, times(5)).generate(6);
        verify(hasher, times(5)).hash(REFERENCE, OtpPurpose.REGISTER_CUSTOMER, CODE);
        verifyNoMoreInteractions(generator, hasher);
        assertNoMutation(challenge);
    }

    @Test
    void syntheticRotationExhaustionDoesNotMutateOrPersistChallenge() {
        var challenge = syntheticChallenge();
        when(challenge.getCodeHash()).thenReturn(HASH);
        when(hasher.generateSyntheticVerifier()).thenReturn(HASH);

        assertThatThrownBy(() -> rotator.reuseOrRotateRecoveryWithoutDelivery(
                challenge, POLICY, AFTER_COOLDOWN, REFERENCE
        )).isInstanceOf(IllegalStateException.class)
                .hasMessage("Unable to generate a distinct OTP replacement");

        verify(hasher, times(5)).generateSyntheticVerifier();
        verifyNoMoreInteractions(hasher);
        verifyNoInteractions(generator);
        assertNoMutation(challenge);
    }

    private OtpChallenge realChallenge() {
        var challenge = pendingChallenge();
        when(challenge.getTargetEmail()).thenReturn(EMAIL);
        return challenge;
    }

    private OtpChallenge syntheticChallenge() {
        var challenge = pendingChallenge();
        when(challenge.isSynthetic()).thenReturn(true);
        return challenge;
    }

    private OtpChallenge pendingChallenge() {
        var challenge = mock(OtpChallenge.class);
        when(challenge.getStatus()).thenReturn(OtpChallengeStatus.PENDING);
        when(challenge.getChallengeReference()).thenReturn(REFERENCE);
        when(challenge.getLastCodeIssuedAt()).thenReturn(ISSUED);
        when(challenge.getExpiresAt()).thenReturn(ISSUED.plusSeconds(300));
        return challenge;
    }

    private void assertReused(OtpChallengeIssuer.IssuanceResult result) {
        assertThat(result.issued().challengeReference()).isEqualTo(REFERENCE);
        assertThat(result.issued().expiresAt()).isEqualTo(ISSUED.plusSeconds(300));
        assertThat(result.issued().codeChanged()).isFalse();
        assertThat(result.issued().delivery()).isNull();
        assertThat(result.snapshot()).isNull();
    }

    private void assertNoMutation(OtpChallenge challenge) {
        verify(challenge, never()).rotateCode(anyString(), any(Instant.class));
        verifyNoInteractions(repository, auditRecorder);
    }
}
