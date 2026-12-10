package com.apexbank.modules.auth.api.login;

import com.apexbank.shared.security.AuthHttpActivation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.assertThat;

class LoginHttpActivationTest {
    @ParameterizedTest
    @ValueSource(strings = {"login.enabled", "otp.enabled", "jwt.enabled", "login.http-enabled"})
    void eachFoundationAndExplicitHttpSwitchIsRequired(String property) {
        var environment = configured("test");
        environment.setProperty("apexbank.auth." + property, "false");
        assertThat(AuthHttpActivation.login(environment)).isFalse();
    }

    @Test
    void mixedProductionProfileAndForwardedConnectionsDisablePublicLogin() {
        assertThat(AuthHttpActivation.login(configured("local", "prod"))).isFalse();
        assertThat(AuthHttpActivation.login(configured("other"))).isFalse();
        assertThat(AuthHttpActivation.login(configured("local")
                .withProperty("server.forward-headers-strategy", "framework"))).isFalse();
    }

    @Test
    void registrationAndLoginAreIndependentlyActivated() {
        var environment = configured("local");
        assertThat(AuthHttpActivation.login(environment)).isTrue();
        assertThat(AuthHttpActivation.registration(environment)).isFalse();
        environment.setProperty("apexbank.auth.otp.http-enabled", "true");
        environment.setProperty("apexbank.auth.login.http-enabled", "false");
        assertThat(AuthHttpActivation.login(environment)).isFalse();
        assertThat(AuthHttpActivation.registration(environment)).isTrue();
    }

    private static MockEnvironment configured(String... profiles) {
        var environment = new MockEnvironment()
                .withProperty("apexbank.auth.login.enabled", "true")
                .withProperty("apexbank.auth.otp.enabled", "true")
                .withProperty("apexbank.auth.jwt.enabled", "true")
                .withProperty("apexbank.auth.login.http-enabled", "true")
                .withProperty("server.forward-headers-strategy", "none");
        environment.setActiveProfiles(profiles);
        return environment;
    }
}
