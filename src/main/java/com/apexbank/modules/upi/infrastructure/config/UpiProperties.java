package com.apexbank.modules.upi.infrastructure.config;

import com.apexbank.modules.upi.domain.identity.DefaultUpiAddress;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "apexbank.upi")
public record UpiProperties(String bankSuffix) {

    public String requireBankSuffix() {

        if (!DefaultUpiAddress.isValidBankSuffix(bankSuffix)) {

            throw new IllegalStateException(
                    "UPI bank suffix is missing or invalid"
            );
        }

        return bankSuffix;
    }
}