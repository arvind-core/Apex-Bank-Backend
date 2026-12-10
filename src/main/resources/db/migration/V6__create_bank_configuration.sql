CREATE TABLE bank_configuration (
                                    id SMALLINT NOT NULL,
                                    otp_length INTEGER NOT NULL,
                                    otp_validity_seconds INTEGER NOT NULL,
                                    otp_max_attempts INTEGER NOT NULL,
                                    otp_consumption_seconds INTEGER NOT NULL,
                                    otp_resend_cooldown_seconds INTEGER NOT NULL,
                                    created_at TIMESTAMPTZ NOT NULL,
                                    updated_at TIMESTAMPTZ NOT NULL,

                                    CONSTRAINT pk_bank_configuration
                                        PRIMARY KEY (id),

                                    CONSTRAINT chk_bank_configuration_singleton
                                        CHECK (id = 1),

                                    CONSTRAINT chk_bank_configuration_otp_length
                                        CHECK (otp_length BETWEEN 4 AND 8),

                                    CONSTRAINT chk_bank_configuration_otp_validity
                                        CHECK (otp_validity_seconds BETWEEN 30 AND 900),

                                    CONSTRAINT chk_bank_configuration_otp_max_attempts
                                        CHECK (otp_max_attempts BETWEEN 1 AND 10),

                                    CONSTRAINT chk_bank_configuration_otp_consumption
                                        CHECK (otp_consumption_seconds BETWEEN 30 AND 600),

                                    CONSTRAINT chk_bank_configuration_otp_resend_cooldown
                                        CHECK (
                                            otp_resend_cooldown_seconds > 0
                                                AND otp_resend_cooldown_seconds < otp_validity_seconds
                                            ),

                                    CONSTRAINT chk_bank_configuration_timestamp_order
                                        CHECK (updated_at >= created_at)
);
