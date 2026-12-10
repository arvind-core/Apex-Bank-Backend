package com.apexbank.modules.auth.api.session;

import com.apexbank.shared.security.AuthHttpActivation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.assertThat;

class SessionHttpActivationTest {
    @ParameterizedTest
    @ValueSource(strings = {"jwt.enabled", "session.enabled", "session.http-enabled"})
    void activationRequiresFoundationAndExplicitHttpSwitch(String property) {
        var environment = configured("test");
        environment.setProperty("apexbank.auth." + property, "false");
        assertThat(AuthHttpActivation.session(environment)).isFalse();
    }

    @Test
    void onlyDirectLocalAndTestProfilesCanActivateSessionRoutes() {
        assertThat(AuthHttpActivation.session(configured("local"))).isTrue();
        assertThat(AuthHttpActivation.session(configured("test"))).isTrue();
        assertThat(AuthHttpActivation.session(configured("local", "prod"))).isFalse();
        assertThat(AuthHttpActivation.session(configured("prod"))).isFalse();
        assertThat(AuthHttpActivation.session(configured("local")
                .withProperty("server.forward-headers-strategy", "native"))).isFalse();
    }

    private static MockEnvironment configured(String... profiles) {
        var environment = new MockEnvironment()
                .withProperty("apexbank.auth.jwt.enabled", "true")
                .withProperty("apexbank.auth.session.enabled", "true")
                .withProperty("apexbank.auth.session.http-enabled", "true")
                .withProperty("server.forward-headers-strategy", "none");
        environment.setActiveProfiles(profiles);
        return environment;
    }
}
