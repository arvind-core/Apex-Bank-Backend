ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK',
        'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN', 'ADMIN_REISSUE_INVITATION', 'EMPLOYEE_CHANGE_PASSWORD')
);

ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_employee_password_change_binding CHECK (
    purpose <> 'EMPLOYEE_CHANGE_PASSWORD' OR (
        request_fingerprint IS NULL AND idempotency_key IS NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL))
    )
);

CREATE UNIQUE INDEX uk_otp_employee_password_change_active ON otp_challenge (user_account_id)
    WHERE purpose = 'EMPLOYEE_CHANGE_PASSWORD' AND status IN ('PENDING', 'VERIFIED');

CREATE INDEX idx_employee_invitation_expiry ON employee_invitation (expires_at, reference);
