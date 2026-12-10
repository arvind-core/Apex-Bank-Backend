package com.apexbank.modules.configuration.support;

import org.springframework.jdbc.core.simple.JdbcClient;

public final class BankConfigurationOtpTestSupport {

    private BankConfigurationOtpTestSupport() {
    }

    public static void insertConfiguration(
            JdbcClient jdbcClient,
            int id,
            int length,
            int validity,
            int attempts,
            int consumption,
            int cooldown
    ) {

        jdbcClient.sql("""
                INSERT INTO bank_configuration (
                    id,
                    otp_length,
                    otp_validity_seconds,
                    otp_max_attempts,
                    otp_consumption_seconds,
                    otp_resend_cooldown_seconds,
                    created_at,
                    updated_at
                )
                VALUES (
                    :id,
                    :length,
                    :validity,
                    :attempts,
                    :consumption,
                    :cooldown,
                    CURRENT_TIMESTAMP,
                    CURRENT_TIMESTAMP
                )
                """)
                .param("id", id)
                .param("length", length)
                .param("validity", validity)
                .param("attempts", attempts)
                .param("consumption", consumption)
                .param("cooldown", cooldown)
                .update();
    }
}
