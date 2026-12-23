package com.apexbank.modules.card.application;

import com.apexbank.shared.exception.ApexBankException;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CardCvvKeysTest {
    private static final String PREFIX = "apexbank.card.cvv-reveal.";
    private static final Instant EXPIRY = Instant.parse("2026-01-01T00:00:00Z");
    private static final UUID CARD = new UUID(0, 10);

    @Test
    void keepsLegacyDerivationAcrossRotationAndPreservesLeadingZeros() {
        var original = new CardCvvKeys(environment("1", "1:" + key(1)));
        var rotated = new CardCvvKeys(environment("2", "1:" + key(1) + ",2:" + key(2)));
        assertThat(original.issuanceVersion()).isEqualTo(1);
        assertThat(rotated.issuanceVersion()).isEqualTo(2);
        String value = original.derive(1, false, CARD, EXPIRY);
        assertThat("048".equals(value)).isTrue();
        var response = new CardRevelations.Cvv(value, 30);
        var json = JsonMapper.builder().build();
        var body = json.readTree(json.writeValueAsString(response));
        assertThat(body.get("cvv").isString() && value.equals(body.get("cvv").asString())).isTrue();
        assertThat(response.toString().contains(value)).isFalse();
        assertThat(value.equals(rotated.derive(1, false, CARD, EXPIRY))).isTrue();
        assertThat(rotated.derive(2, true, CARD, EXPIRY).matches("[0-9]{3}")).isTrue();

        var withoutHistory = new CardCvvKeys(environment("2", "2:" + key(2)));
        assertThatThrownBy(() -> withoutHistory.derive(1, false, CARD, EXPIRY))
                .isInstanceOfSatisfying(ApexBankException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo("CARD_REVEAL_UNAVAILABLE"));
    }

    @Test
    void malformedOrReusedKeysAndDisallowedProfilesFailClosed() {
        for (String mapping : List.of("", "1:", "1:not-base64", "1:AAAA", "01:" + key(1), "0:" + key(1),
                "1:" + key(1) + ",1:" + key(2), "1:" + key(1) + ",2:" + key(1),
                "1:" + Base64.getEncoder().encodeToString(new byte[32]))) {
            var keys = new CardCvvKeys(environment("1", mapping));
            assertThat(keys.available(1)).isFalse();
            assertThat(keys.issuanceVersion()).isEqualTo(1);
        }
        var reused = environment("1", "1:" + key(1)).withProperty("apexbank.auth.otp.hmac-key", key(1));
        assertThat(new CardCvvKeys(reused).available(1)).isFalse();
        var invalidActive = new CardCvvKeys(environment("5", "1:" + key(1)));
        assertThat(invalidActive.available(1)).isFalse();
        var prod = environment("1", "1:" + key(1));
        prod.setActiveProfiles("local", "prod");
        assertThat(new CardCvvKeys(prod).available(1)).isFalse();
        var disabled = environment("1", "1:" + key(1)).withProperty(PREFIX + "enabled", "false");
        assertThat(new CardCvvKeys(disabled).available(1)).isFalse();
    }

    private static MockEnvironment environment(String active, String mapping) {
        var environment = new MockEnvironment().withProperty("server.forward-headers-strategy", "none")
                .withProperty("apexbank.auth.jwt.enabled", "true").withProperty("apexbank.auth.otp.enabled", "true")
                .withProperty("apexbank.auth.session.enabled", "true")
                .withProperty("apexbank.account.http-enabled", "true").withProperty(PREFIX + "enabled", "true")
                .withProperty(PREFIX + "active-key-version", active).withProperty(PREFIX + "derivation-keys", mapping);
        environment.setActiveProfiles("test");
        return environment;
    }

    private static String key(int start) {
        byte[] bytes = new byte[32];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) (start + i);
        }
        return Base64.getEncoder().encodeToString(bytes);
    }
}
