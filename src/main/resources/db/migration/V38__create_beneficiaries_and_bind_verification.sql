ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK',
        'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN', 'ADMIN_REISSUE_INVITATION', 'EMPLOYEE_CHANGE_PASSWORD',
        'CUSTOMER_ACCOUNT_SUSPENSION', 'CUSTOMER_ACCOUNT_REACTIVATION', 'CUSTOMER_TRANSFER_AUTHORIZATION', 'CUSTOMER_BENEFICIARY_CREATION')
);

ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_beneficiary_binding CHECK (
    purpose <> 'CUSTOMER_BENEFICIARY_CREATION' OR (
        user_account_id IS NOT NULL AND request_fingerprint IS NOT NULL AND idempotency_key IS NOT NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL
                AND context_payload ?& ARRAY['accountId', 'generation', 'authRevision']))
    )
);

ALTER TABLE bank_configuration ADD COLUMN max_beneficiaries INTEGER CHECK (max_beneficiaries > 0);

CREATE TABLE beneficiary (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customer (id),
    recipient_account_id UUID NOT NULL REFERENCES account (id),
    nickname VARCHAR(80) CHECK (nickname IS NULL OR btrim(nickname) <> ''),
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    usable_at TIMESTAMPTZ NOT NULL CHECK (usable_at = created_at + interval '30 minutes'),
    updated_at TIMESTAMPTZ NOT NULL CHECK (isfinite(updated_at) AND updated_at >= created_at),
    CONSTRAINT uk_beneficiary_recipient UNIQUE (customer_id, recipient_account_id)
);

CREATE INDEX idx_beneficiary_customer_page ON beneficiary (customer_id, created_at DESC, id DESC);

CREATE FUNCTION keep_beneficiary_recipient_immutable() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.customer_id, NEW.recipient_account_id)
            IS DISTINCT FROM (OLD.id, OLD.customer_id, OLD.recipient_account_id) THEN
        RAISE EXCEPTION 'A saved beneficiary recipient is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER immutable_beneficiary_recipient BEFORE UPDATE ON beneficiary
    FOR EACH ROW EXECUTE FUNCTION keep_beneficiary_recipient_immutable();
