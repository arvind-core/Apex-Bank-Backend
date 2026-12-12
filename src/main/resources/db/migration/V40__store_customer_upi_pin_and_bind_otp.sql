ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK', 'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN',
        'ADMIN_REISSUE_INVITATION', 'EMPLOYEE_CHANGE_PASSWORD', 'CUSTOMER_ACCOUNT_SUSPENSION',
        'CUSTOMER_ACCOUNT_REACTIVATION', 'CUSTOMER_TRANSFER_AUTHORIZATION',
        'CUSTOMER_BENEFICIARY_CREATION', 'CUSTOMER_UPI_PIN_MANAGEMENT')
);

ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_upi_pin_binding CHECK (
    purpose <> 'CUSTOMER_UPI_PIN_MANAGEMENT' OR (
        user_account_id IS NOT NULL AND request_fingerprint IS NOT NULL AND idempotency_key IS NOT NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL
                AND context_payload ?& ARRAY['customerId', 'generation', 'authRevision']
                AND jsonb_typeof(context_payload->'customerId') = 'string'
                AND jsonb_typeof(context_payload->'generation') = 'string'
                AND jsonb_typeof(context_payload->'authRevision') = 'string'))
    )
);

CREATE TABLE customer_upi_pin (
    customer_id UUID PRIMARY KEY REFERENCES customer (id),
    revision UUID NOT NULL,
    pin_hash VARCHAR(255) NOT NULL CHECK (pin_hash LIKE '$argon2id$%'),
    updated_at TIMESTAMPTZ NOT NULL CHECK (isfinite(updated_at))
);
