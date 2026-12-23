ALTER TABLE otp_challenge
    ADD COLUMN recovery_suppressed BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT chk_otp_suppressed_recovery
        CHECK (NOT recovery_suppressed OR (
            user_account_id IS NOT NULL AND status = 'PENDING'
            AND purpose IN ('FORGOT_USER_ID', 'FORGOT_PASSWORD', 'EMPLOYEE_FORGOT_USER_ID', 'EMPLOYEE_FORGOT_PASSWORD')
        ));
