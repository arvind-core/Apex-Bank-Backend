package com.apexbank.modules.account.api.metadata;

import com.apexbank.modules.account.application.metadata.ReadAccountMetadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class AccountMetadataHttpActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(ReadAccountMetadata.class, () -> mock(ReadAccountMetadata.class))
            .withUserConfiguration(AccountMetadataController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void defaultsToDisabled() {
        direct.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(AccountMetadataController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void supportsExplicitDirectActivation(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(AccountMetadataController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void rejectsUnapprovedProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(AccountMetadataController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"native", "framework"})
    void rejectsForwardedHeaders(String strategy) {
        enabled("test").withPropertyValues("server.forward-headers-strategy=" + strategy)
                .run(context -> assertThat(context).doesNotHaveBean(AccountMetadataController.class));
    }

    @Test
    void requiresJwt() {
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(AccountMetadataController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return direct.withPropertyValues("apexbank.account.http-enabled=true", "spring.profiles.active=" + profile);
    }
}
