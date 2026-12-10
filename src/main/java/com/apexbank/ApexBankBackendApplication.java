package com.apexbank;

import com.apexbank.modules.auth.infrastructure.bootstrap.FirstAdminBootstrapCli;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class ApexBankBackendApplication {

    static void main(String[] args) {
        if (FirstAdminBootstrapCli.isRequested(args)) {
            int exitCode = FirstAdminBootstrapCli.run(
                    args,
                    System.getenv(),
                    new SpringApplication(
                            ApexBankBackendApplication.class
                    )
            );

            System.exit(exitCode);
            return;
        }

        SpringApplication.run(
                ApexBankBackendApplication.class,
                args
        );
    }
}