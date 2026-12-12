ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK',
        'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN', 'ADMIN_REISSUE_INVITATION', 'EMPLOYEE_CHANGE_PASSWORD',
        'CUSTOMER_ACCOUNT_SUSPENSION', 'CUSTOMER_ACCOUNT_REACTIVATION')
);

ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_customer_account_lifecycle_binding CHECK (
    purpose NOT IN ('CUSTOMER_ACCOUNT_SUSPENSION', 'CUSTOMER_ACCOUNT_REACTIVATION') OR (
        user_account_id IS NOT NULL AND request_fingerprint IS NOT NULL AND idempotency_key IS NOT NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL
                AND context_payload ?& ARRAY['accountId', 'generation', 'authRevision']))
    )
);

CREATE INDEX idx_account_suspension_deadline ON account (suspended_until)
    WHERE suspended_until IS NOT NULL;

CREATE INDEX idx_account_closure_cooling_deadline ON account (closure_cooling_ends_at)
    WHERE closure_cooling_ends_at IS NOT NULL;
