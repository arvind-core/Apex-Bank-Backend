package com.apexbank.modules.auth.infrastructure.bootstrap;

import lombok.extern.slf4j.Slf4j;
import com.apexbank.modules.auth.application.bootstrap.FirstAdminProvisioningService;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.context.ConfigurableApplicationContext;

@Slf4j
public final class FirstAdminBootstrapCli {

    private static final String BOOTSTRAP_FLAG =
            "--bootstrap-first-admin";

    private static final int SUCCESS = 0;
    private static final int FAILURE = 1;
    private static final int INVALID_CONFIGURATION = 2;

    private FirstAdminBootstrapCli() {
    }

    public static boolean isRequested(String[] args) {
        return Arrays.stream(args)
                .anyMatch(BOOTSTRAP_FLAG::equals);
    }

    public static int run(
            String[] args,
            Map<String, String> environment,
            SpringApplication application
    ) {
        if (args.length != 1 || !BOOTSTRAP_FLAG.equals(args[0])) {
            System.err.println(
                    "Invalid First Admin bootstrap invocation."
            );

            return INVALID_CONFIGURATION;
        }

        BootstrapInput input;

        try {
            input = BootstrapInput.from(environment);
        } catch (IllegalArgumentException exception) {
            System.err.println(
                    "Required First Admin bootstrap configuration is missing or blank."
            );

            return INVALID_CONFIGURATION;
        }

        try {
            application.setWebApplicationType(
                    WebApplicationType.NONE
            );

            application.setAddCommandLineProperties(true);

            application.addPrimarySources(
                    Set.of(FirstAdminProvisioningService.class)
            );

            application.addInitializers(context -> {
                if (application.getWebApplicationType()
                        != WebApplicationType.NONE) {
                    throw new IllegalStateException(
                            "First Admin bootstrap requires non-web mode"
                    );
                }
            });

            try (ConfigurableApplicationContext context =
                         application.run(
                                 "--spring.main.web-application-type=none",
                                 "--spring.datasource.hikari.data-source-properties[logServerErrorDetail]=false",
                                 "--spring.jpa.show-sql=false",
                                 "--logging.level.org.hibernate.orm.jdbc.bind=OFF",
                                 "--logging.level.org.hibernate.orm.jdbc.extract=OFF"
                         )) {

                FirstAdminProvisioningService provisioningService =
                        context.getBean(
                                FirstAdminProvisioningService.class
                        );

                try {
                    provisioningService.provision(
                            input.loginId(),
                            input.password(),
                            input.fullName(),
                            input.employeeNumber(),
                            input.email()
                    );
                } catch (IllegalArgumentException exception) {
                    System.err.println(
                            "Invalid First Admin bootstrap input."
                    );

                    return INVALID_CONFIGURATION;
                }
            }

            System.out.println(
                    "First Admin bootstrap completed successfully."
            );

            return SUCCESS;

        } catch (RuntimeException exception) {
            log.atError()
                    .addKeyValue("event", "FIRST_ADMIN_BOOTSTRAP_FAILED")
                    .addKeyValue("operation", "FIRST_ADMIN_BOOTSTRAP")
                    .addKeyValue("outcome", "FAILED")
                    .addKeyValue("errorCode", "FIRST_ADMIN_BOOTSTRAP_FAILED")
                    .addKeyValue("exceptionType", exception.getClass().getName())
                    .log("First Admin bootstrap did not complete");
            System.err.println(
                    "First Admin bootstrap failed or was rejected."
            );

            return FAILURE;
        }
    }

    private record BootstrapInput(
            String loginId,
            String password,
            String fullName,
            String employeeNumber,
            String email
    ) {
        private static BootstrapInput from(
                Map<String, String> environment
        ) {
            return new BootstrapInput(
                    required(environment, "APEXBANK_BOOTSTRAP_LOGIN_ID"),
                    required(environment, "APEXBANK_BOOTSTRAP_PASSWORD"),
                    required(environment, "APEXBANK_BOOTSTRAP_FULL_NAME"),
                    required(environment, "APEXBANK_BOOTSTRAP_EMPLOYEE_NUMBER"),
                    required(environment, "APEXBANK_BOOTSTRAP_EMAIL")
            );
        }

        private static String required(
                Map<String, String> environment,
                String variableName
        ) {
            String value = environment.get(variableName);

            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(
                        "Missing or blank bootstrap configuration: "
                                + variableName
                );
            }

            return value;
        }

        @Override
        public String toString() {
            return "BootstrapInput[REDACTED]";
        }
    }
}
