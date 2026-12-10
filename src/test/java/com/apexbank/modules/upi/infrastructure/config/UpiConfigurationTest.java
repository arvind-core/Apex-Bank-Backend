package com.apexbank.modules.upi.infrastructure.config;

import com.apexbank.modules.customer.application.identity.CustomerIdentityService;
import com.apexbank.modules.upi.application.initialization.DefaultUpiReservationService;
import com.apexbank.modules.upi.infrastructure.persistence.identity.UpiRepository;
import java.time.Clock;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class UpiConfigurationTest {

    private final ApplicationContextRunner contextRunner =
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(
                            ConfigurationPropertiesAutoConfiguration.class
                    ))
                    .withUserConfiguration(UpiConfig.class);

    @Test
    void bindsExplicitSuffix() {

        contextRunner
                .withPropertyValues(
                        "apexbank.upi.bank-suffix=upi-test"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThat(context)
                            .hasSingleBean(UpiProperties.class);

                    assertThat(context.getBean(
                            UpiProperties.class
                    ).requireBankSuffix())
                            .isEqualTo("upi-test");
                });
    }

    @Test
    void missingSuffixDoesNotPreventStartup() {

        contextRunner.run(context -> {

            assertThat(context).hasNotFailed();

            assertThatThrownBy(() ->
                    context.getBean(UpiProperties.class)
                            .requireBankSuffix()
            )
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage(
                            "UPI bank suffix is missing or invalid"
                    );
        });
    }

    @Test
    void invalidSuffixBindsButCannotBeUsed() {

        contextRunner
                .withPropertyValues(
                        "apexbank.upi.bank-suffix=invalid@suffix"
                )
                .run(context -> {

                    assertThat(context).hasNotFailed();

                    assertThatThrownBy(() ->
                            context.getBean(UpiProperties.class)
                                    .requireBankSuffix()
                    ).isInstanceOf(IllegalStateException.class);
                });
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {
            " ",
            "UPI",
            "invalid@suffix",
            "upi test"
    })
    void unavailableSuffixPreventsPersistence(String suffix) {

        UUID customerId = UUID.randomUUID();

        CustomerIdentityService customerIdentityService =
                mock(CustomerIdentityService.class);

        UpiRepository repository = mock(UpiRepository.class);

        when(customerIdentityService
                .requirePhoneNumberForUpdate(customerId))
                .thenReturn("9876543210");

        DefaultUpiReservationService service =
                new DefaultUpiReservationService(
                        customerIdentityService,
                        new UpiProperties(suffix),
                        repository,
                        Clock.systemUTC()
                );

        assertThatThrownBy(() -> service.reserve(customerId))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage(
                        "UPI bank suffix is missing or invalid"
                );

        verifyNoInteractions(repository);
    }
}