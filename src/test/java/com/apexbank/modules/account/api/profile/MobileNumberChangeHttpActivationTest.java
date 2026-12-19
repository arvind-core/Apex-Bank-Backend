package com.apexbank.modules.account.api.profile;

import com.apexbank.modules.account.application.mapping.ReplaceMobileNumber;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class MobileNumberChangeHttpActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(ReplaceMobileNumber.class, () -> mock(ReplaceMobileNumber.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withUserConfiguration(MobileNumberChangeController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true",
                    "apexbank.auth.otp.enabled=true", "apexbank.customer.profile.http-enabled=true");

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void enablesOnlyDirectLocalAndTest(String profile) {
        direct.withPropertyValues("spring.profiles.active=" + profile)
                .run(app -> assertThat(app).hasSingleBean(MobileNumberChangeController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "test,prod", "local,prod", "staging"})
    void blocksOtherProfiles(String profile) {
        direct.withPropertyValues("spring.profiles.active=" + profile)
                .run(app -> assertThat(app).doesNotHaveBean(MobileNumberChangeController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"apexbank.auth.otp.enabled=false", "apexbank.auth.jwt.enabled=false",
            "apexbank.customer.profile.http-enabled=false", "server.forward-headers-strategy=native"})
    void requiresEachDirectActivationSetting(String disabled) {
        direct.withPropertyValues("spring.profiles.active=test", disabled)
                .run(app -> assertThat(app).doesNotHaveBean(MobileNumberChangeController.class));
    }
}
