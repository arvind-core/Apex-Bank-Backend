package com.apexbank.modules.customer.api.profile;

import com.apexbank.modules.customer.application.preferences.CustomerPreferencesService;
import com.apexbank.modules.customer.application.photo.ProfilePhotoAccess;
import com.apexbank.modules.customer.application.photo.ProfilePhotoLifecycle;
import com.apexbank.modules.customer.application.profile.CurrentCustomerProfile;
import com.apexbank.modules.customer.application.profile.CustomerProfileChanges;
import com.apexbank.modules.customer.application.profile.UpdateCustomerNickname;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.WebApplicationContextRunner;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CustomerProfileHttpActivationTest {
    private final WebApplicationContextRunner direct = new WebApplicationContextRunner()
            .withBean(CurrentCustomerProfile.class, () -> mock(CurrentCustomerProfile.class))
            .withBean(UpdateCustomerNickname.class, () -> mock(UpdateCustomerNickname.class))
            .withBean(CustomerPreferencesService.class, () -> mock(CustomerPreferencesService.class))
            .withBean(JsonMapper.class, () -> JsonMapper.builder().build())
            .withBean(CustomerProfileChanges.class, () -> mock(CustomerProfileChanges.class))
            .withBean(ProfilePhotoAccess.class, () -> mock(ProfilePhotoAccess.class))
            .withBean(ProfilePhotoLifecycle.class, () -> mock(ProfilePhotoLifecycle.class))
            .withUserConfiguration(CustomerProfileController.class, ProfileChangeRequestController.class,
                    CustomerProfilePhotoController.class)
            .withPropertyValues("server.forward-headers-strategy=none", "apexbank.auth.jwt.enabled=true");

    @Test
    void missingSwitchDoesNotRegisterController() {
        direct.withPropertyValues("spring.profiles.active=test")
                .run(context -> assertThat(context).doesNotHaveBean(CustomerProfileController.class)
                        .doesNotHaveBean(ProfileChangeRequestController.class)
                        .doesNotHaveBean(CustomerProfilePhotoController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"local", "test"})
    void registersControllerForExplicitDirectLocalAndTestActivation(String profile) {
        enabled(profile).run(context -> assertThat(context).hasSingleBean(CustomerProfileController.class)
                .hasSingleBean(ProfileChangeRequestController.class).hasSingleBean(CustomerProfilePhotoController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"prod", "local,prod", "test,prod", "staging"})
    void blocksUnsupportedProfiles(String profile) {
        enabled(profile).run(context -> assertThat(context).doesNotHaveBean(CustomerProfileController.class)
                        .doesNotHaveBean(ProfileChangeRequestController.class)
                        .doesNotHaveBean(CustomerProfilePhotoController.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"native", "framework"})
    void blocksForwardedHeaders(String strategy) {
        enabled("test").withPropertyValues("server.forward-headers-strategy=" + strategy)
                .run(context -> assertThat(context).doesNotHaveBean(CustomerProfileController.class)
                        .doesNotHaveBean(ProfileChangeRequestController.class)
                        .doesNotHaveBean(CustomerProfilePhotoController.class));
    }

    @Test
    void requiresJwtActivation() {
        enabled("test").withPropertyValues("apexbank.auth.jwt.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(CustomerProfileController.class)
                        .doesNotHaveBean(ProfileChangeRequestController.class)
                        .doesNotHaveBean(CustomerProfilePhotoController.class));
    }

    private WebApplicationContextRunner enabled(String profile) {
        return direct.withPropertyValues("apexbank.customer.profile.http-enabled=true",
                "spring.profiles.active=" + profile);
    }
}
