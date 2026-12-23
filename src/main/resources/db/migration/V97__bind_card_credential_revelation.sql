ALTER TABLE debit_card
    ADD COLUMN cvv_key_version INTEGER NOT NULL DEFAULT 1,
    ADD CONSTRAINT chk_debit_card_cvv_key_version CHECK (cvv_key_version > 0);

ALTER TABLE credit_card
    ADD COLUMN cvv_key_version INTEGER NOT NULL DEFAULT 1,
    ADD CONSTRAINT chk_credit_card_cvv_key_version CHECK (cvv_key_version > 0);

CREATE FUNCTION guard_card_cvv_key_version() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.cvv_key_version IS DISTINCT FROM OLD.cvv_key_version THEN
        RAISE EXCEPTION 'Card CVV key version is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER immutable_debit_card_cvv_key_version
    BEFORE UPDATE ON debit_card FOR EACH ROW EXECUTE FUNCTION guard_card_cvv_key_version();
CREATE TRIGGER immutable_credit_card_cvv_key_version
    BEFORE UPDATE ON credit_card FOR EACH ROW EXECUTE FUNCTION guard_card_cvv_key_version();

ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD',
        'EMPLOYEE_FORGOT_USER_ID', 'EMPLOYEE_FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_LINK', 'TELEGRAM_UNLINK', 'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN',
        'ADMIN_REISSUE_INVITATION', 'ADMIN_REACTIVATE_MANAGER', 'EMPLOYEE_CHANGE_PASSWORD', 'CUSTOMER_ACCOUNT_SUSPENSION',
        'CUSTOMER_ACCOUNT_REACTIVATION', 'CUSTOMER_TRANSFER_AUTHORIZATION',
        'CUSTOMER_BENEFICIARY_CREATION', 'CUSTOMER_UPI_PIN_MANAGEMENT', 'CUSTOMER_DEBIT_CARD_ACTIVATION',
        'CUSTOMER_DEBIT_CARD_PIN_MANAGEMENT', 'CUSTOMER_DEBIT_CARD_SERVICING',
        'CUSTOMER_CREDIT_CARD_ACTIVATION', 'CUSTOMER_CREDIT_CARD_PIN', 'CUSTOMER_CREDIT_CARD_CONTROLS',
        'CUSTOMER_CREDIT_CARD_BLOCK', 'CUSTOMER_CREDIT_CARD_UNBLOCK', 'CUSTOMER_CREDIT_CARD_PURCHASE',
        'CUSTOMER_CREDIT_CARD_LIMIT', 'CUSTOMER_CREDIT_CARD_AUTOPAY', 'CUSTOMER_CREDIT_CARD_REPAYMENT',
        'CUSTOMER_CREDIT_CARD_CREDIT_SETTLEMENT', 'CUSTOMER_LOAN_MANDATE', 'CUSTOMER_LOAN_OFFER_ACCEPTANCE',
        'CUSTOMER_LOAN_PAYMENT_ACCOUNT', 'CUSTOMER_LOAN_EMI_PAYMENT', 'CUSTOMER_LOAN_EARLY_CLOSURE',
        'CUSTOMER_DEBIT_CARD_NUMBER_REVEAL',
        'CUSTOMER_DEBIT_CARD_CVV_REVEAL',
        'CUSTOMER_CREDIT_CARD_NUMBER_REVEAL',
        'CUSTOMER_CREDIT_CARD_CVV_REVEAL')
);

ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_card_reveal_binding CHECK (
    purpose NOT IN ('CUSTOMER_DEBIT_CARD_NUMBER_REVEAL',
        'CUSTOMER_DEBIT_CARD_CVV_REVEAL',
        'CUSTOMER_CREDIT_CARD_NUMBER_REVEAL',
        'CUSTOMER_CREDIT_CARD_CVV_REVEAL') OR (
        user_account_id IS NOT NULL AND request_fingerprint IS NOT NULL AND idempotency_key IS NOT NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL
                AND context_payload ?& ARRAY['cardId', 'generation', 'authRevision']
                AND jsonb_typeof(context_payload->'cardId') = 'string'
                AND jsonb_typeof(context_payload->'generation') = 'string'
                AND jsonb_typeof(context_payload->'authRevision') = 'string'))
    )
);

CREATE UNIQUE INDEX ux_otp_card_reveal_attempt
    ON otp_challenge (user_account_id, purpose, idempotency_key)
    WHERE purpose IN ('CUSTOMER_DEBIT_CARD_NUMBER_REVEAL',
        'CUSTOMER_DEBIT_CARD_CVV_REVEAL',
        'CUSTOMER_CREDIT_CARD_NUMBER_REVEAL',
        'CUSTOMER_CREDIT_CARD_CVV_REVEAL');
