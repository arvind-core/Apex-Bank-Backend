package com.apexbank.modules.auth.infrastructure.bootstrap;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(OutputCaptureExtension.class)
class FirstAdminBootstrapCliTest {

    private static final String BOOTSTRAP_FLAG =
            "--bootstrap-first-admin";

    private static final String RAW_PASSWORD =
            "Test-Only-Secret-Password!2026";

    @Test
    void recognizesOnlyExplicitBootstrapFlag() {
        assertThat(FirstAdminBootstrapCli.isRequested(
                new String[]{BOOTSTRAP_FLAG}
        )).isTrue();

        assertThat(FirstAdminBootstrapCli.isRequested(
                new String[]{}
        )).isFalse();

        assertThat(FirstAdminBootstrapCli.isRequested(
                new String[]{"--spring.profiles.active=prod"}
        )).isFalse();

        assertThat(FirstAdminBootstrapCli.isRequested(
                new String[]{"--bootstrap-first-admin=false"}
        )).isFalse();

        assertThat(FirstAdminBootstrapCli.isRequested(
                new String[]{"--bootstrap-first-admin=true"}
        )).isFalse();
    }

    @Test
    void rejectsInvocationWithoutExplicitFlag(
            CapturedOutput output
    ) {
        SpringApplication application =
                mock(SpringApplication.class);

        int exitCode = FirstAdminBootstrapCli.run(
                new String[]{},
                validEnvironment(),
                application
        );

        assertThat(exitCode).isEqualTo(2);

        verifyNoInteractions(application);

        assertThat(output.getAll())
                .doesNotContain(RAW_PASSWORD);
    }

    @Test
    void rejectsAdditionalCommandLineArguments(
            CapturedOutput output
    ) {
        SpringApplication application =
                mock(SpringApplication.class);

        int exitCode = FirstAdminBootstrapCli.run(
                new String[]{
                        BOOTSTRAP_FLAG,
                        "--password=" + RAW_PASSWORD
                },
                validEnvironment(),
                application
        );

        assertThat(exitCode).isEqualTo(2);

        verifyNoInteractions(application);

        assertThat(output.getAll())
                .doesNotContain(RAW_PASSWORD);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "APEXBANK_BOOTSTRAP_LOGIN_ID",
            "APEXBANK_BOOTSTRAP_PASSWORD",
            "APEXBANK_BOOTSTRAP_FULL_NAME",
            "APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER",
            "APEXBANK_BOOTSTRAP_EMAIL"
    })
    void rejectsMissingEnvironmentVariableBeforeStartup(
            String missingVariable,
            CapturedOutput output
    ) {
        SpringApplication application =
                mock(SpringApplication.class);

        Map<String, String> environment = validEnvironment();

        environment.remove(missingVariable);

        int exitCode = FirstAdminBootstrapCli.run(
                new String[]{BOOTSTRAP_FLAG},
                environment,
                application
        );

        assertThat(exitCode).isEqualTo(2);

        verifyNoInteractions(application);

        assertThat(output.getAll())
                .doesNotContain(RAW_PASSWORD);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "APEXBANK_BOOTSTRAP_LOGIN_ID",
            "APEXBANK_BOOTSTRAP_PASSWORD",
            "APEXBANK_BOOTSTRAP_FULL_NAME",
            "APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER",
            "APEXBANK_BOOTSTRAP_EMAIL"
    })
    void rejectsBlankEnvironmentVariableBeforeStartup(
            String blankVariable,
            CapturedOutput output
    ) {
        SpringApplication application =
                mock(SpringApplication.class);

        Map<String, String> environment = validEnvironment();

        environment.put(blankVariable, "   ");

        int exitCode = FirstAdminBootstrapCli.run(
                new String[]{BOOTSTRAP_FLAG},
                environment,
                application
        );

        assertThat(exitCode).isEqualTo(2);

        verifyNoInteractions(application);

        assertThat(output.getAll())
                .doesNotContain(RAW_PASSWORD);
    }

    private static Map<String, String> validEnvironment() {
        return new HashMap<>(Map.of(
                "APEXBANK_BOOTSTRAP_LOGIN_ID",
                "admin.bootstrap",

                "APEXBANK_BOOTSTRAP_PASSWORD",
                RAW_PASSWORD,

                "APEXBANK_BOOTSTRAP_FULL_NAME",
                "First Administrator",

                "APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER",
                "EMP-0001",

                "APEXBANK_BOOTSTRAP_EMAIL",
                "admin@apexbank.com"
        ));
    }
}