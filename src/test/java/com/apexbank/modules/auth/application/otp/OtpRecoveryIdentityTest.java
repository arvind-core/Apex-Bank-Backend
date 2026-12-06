package com.apexbank.modules.auth.application.otp;

import com.apexbank.modules.auth.domain.otp.OtpPurpose;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OtpRecoveryIdentityTest {

    private static final String DIGEST =
            "a".repeat(64);

    @Test
    void normalizesRecoveryEmail() {

        assertThat(
                OtpRecoveryIdentity.canonicalIdentifier(
                        OtpPurpose.FORGOT_USER_ID,
                        " Customer@Example.com "
                )
        ).isEqualTo("email:customer@example.com");
    }

    @Test
    void normalizesRecoveryLoginId() {

        assertThat(
                OtpRecoveryIdentity.canonicalIdentifier(
                        OtpPurpose.FORGOT_PASSWORD,
                        " Customer123 "
                )
        ).isEqualTo("login:customer123");
    }

    @Test
    void recoveryNamespacesRemainDistinct() {

        String emailIdentity =
                OtpRecoveryIdentity.canonicalIdentifier(
                        OtpPurpose.FORGOT_USER_ID,
                        "identifier"
                );

        String loginIdentity =
                OtpRecoveryIdentity.canonicalIdentifier(
                        OtpPurpose.FORGOT_PASSWORD,
                        "identifier"
                );

        assertThat(emailIdentity)
                .isNotEqualTo(loginIdentity);
    }

    @Test
    void persistsAndRestoresDigestBinding() {

        var identity =
                new OtpRecoveryIdentity(DIGEST, "b".repeat(64));

        assertThat(identity.toContextPayload())
                .containsExactlyEntriesOf(
                        Map.of(
                                "recoveryIdentityDigest",
                                DIGEST,
                                "recoveryRateLimitDigest", "b".repeat(64)
                        )
                );

        assertThat(
                OtpRecoveryIdentity.fromContextPayload(
                        identity.toContextPayload())
        ).contains(identity);

        assertThat(identity.toString())
                .doesNotContain(DIGEST);
    }

    @Test
    void rejectsMissingOrMalformedBindings() {

        assertThat(OtpRecoveryIdentity
                .fromContextPayload(null))
                .isEmpty();

        assertThat(OtpRecoveryIdentity
                .fromContextPayload(Map.of()))
                .isEmpty();

        assertThat(OtpRecoveryIdentity
                .fromContextPayload(Map.of(
                        "recoveryIdentityDigest", 123)))
                .isEmpty();

        assertThat(OtpRecoveryIdentity
                .fromContextPayload(Map.of(
                        "recoveryIdentityDigest", "invalid")))
                .isEmpty();

        assertThatThrownBy(() ->
                new OtpRecoveryIdentity("invalid", DIGEST))
                .isInstanceOf(
                        IllegalArgumentException.class);

        assertThatThrownBy(() ->
                OtpRecoveryIdentity.canonicalIdentifier(
                        OtpPurpose.LOGIN, "customer"))
                .isInstanceOf(
                        IllegalArgumentException.class);
    }
    @Test
    void loginBindingPreservesCaseWhileQuotaFoldsCase() {
        assertThat(OtpRecoveryIdentity.bindingIdentifier(
                OtpPurpose.FORGOT_PASSWORD, " Customer123 "))
                .isEqualTo("login:Customer123");
        assertThat(OtpRecoveryIdentity.canonicalIdentifier(
                OtpPurpose.FORGOT_PASSWORD, "Customer123"))
                .isEqualTo(OtpRecoveryIdentity.canonicalIdentifier(
                        OtpPurpose.FORGOT_PASSWORD, "customer123"));
        assertThat(OtpRecoveryIdentity.fromContextPayload(
                Map.of("recoveryIdentityDigest", DIGEST))).isEmpty();
    }
}
