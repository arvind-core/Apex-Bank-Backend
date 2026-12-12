ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK',
        'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN', 'ADMIN_REISSUE_INVITATION', 'EMPLOYEE_CHANGE_PASSWORD',
        'CUSTOMER_ACCOUNT_SUSPENSION', 'CUSTOMER_ACCOUNT_REACTIVATION', 'CUSTOMER_TRANSFER_AUTHORIZATION')
);

ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_transfer_binding CHECK (
    purpose <> 'CUSTOMER_TRANSFER_AUTHORIZATION' OR (
        user_account_id IS NOT NULL AND request_fingerprint IS NOT NULL AND idempotency_key IS NOT NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL
                AND context_payload ?& ARRAY['accountId', 'generation', 'authRevision']))
    )
);

ALTER TABLE transaction_party ADD COLUMN account_ifsc_snapshot VARCHAR(11),
    ADD COLUMN account_holder_snapshot VARCHAR(160),
    ADD CONSTRAINT chk_transfer_party_display_snapshots CHECK (
        (account_ifsc_snapshot IS NULL AND account_holder_snapshot IS NULL)
        OR (transfer_role IS NOT NULL AND account_ifsc_snapshot IS NOT NULL
            AND account_ifsc_snapshot COLLATE "C" ~ '^APEX0[0-9]{6}$'
            AND account_holder_snapshot IS NOT NULL AND btrim(account_holder_snapshot) <> '')
    );

CREATE FUNCTION require_transfer_party_display_snapshots() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.account_ifsc_snapshot IS NULL OR NEW.account_holder_snapshot IS NULL
        OR NOT EXISTS (SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id
            AND transaction_type = 'ACCOUNT_TRANSFER') THEN
        RAISE EXCEPTION 'Transfer party requires its participant snapshots' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER require_transfer_party_snapshots BEFORE INSERT ON transaction_party
    FOR EACH ROW WHEN (NEW.transfer_role IS NOT NULL) EXECUTE FUNCTION require_transfer_party_display_snapshots();
