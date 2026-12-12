ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK',
        'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN', 'ADMIN_REISSUE_INVITATION')
);

ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_provisioning_binding CHECK (
    purpose NOT IN ('ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN', 'ADMIN_REISSUE_INVITATION')
    OR (
        request_fingerprint IS NOT NULL AND request_fingerprint ~ '^[0-9a-f]{64}$'
        AND idempotency_key IS NOT NULL AND idempotency_key ~ '^[0-9a-f]{64}$'
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL))
    )
);

-- A pending instance survives individual invitation generations. Only pending
-- identities participate in reissue authorization.
CREATE TABLE pending_employee_provisioning (
    id UUID PRIMARY KEY,
    employee_id UUID NOT NULL UNIQUE REFERENCES employee (id),
    generation BIGINT NOT NULL CHECK (generation > 0)
);
