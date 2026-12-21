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
        'CUSTOMER_LOAN_PAYMENT_ACCOUNT', 'CUSTOMER_LOAN_EMI_PAYMENT', 'CUSTOMER_LOAN_EARLY_CLOSURE')
);

CREATE TABLE telegram_link_challenge (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customer (id),
    proof_reference UUID NOT NULL,
    auth_revision BIGINT NOT NULL CHECK (auth_revision > 0),
    linkage_revision UUID NOT NULL,
    token_hash CHAR(64) NOT NULL UNIQUE CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    status VARCHAR(8) NOT NULL CHECK (status IN ('PENDING', 'MATCHED', 'CONSUMED', 'EXPIRED')),
    matched_telegram_chat_id BIGINT CHECK (matched_telegram_chat_id > 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    CHECK ((status = 'MATCHED') = (matched_telegram_chat_id IS NOT NULL)),
    CHECK ((status = 'CONSUMED') = (consumed_at IS NOT NULL)),
    CHECK (expires_at > created_at)
);
CREATE UNIQUE INDEX ux_telegram_link_active_customer ON telegram_link_challenge (customer_id)
    WHERE status IN ('PENDING', 'MATCHED');
CREATE INDEX ix_telegram_link_latest ON telegram_link_challenge (customer_id, created_at DESC, id DESC);
CREATE INDEX ix_telegram_link_cleanup ON telegram_link_challenge (expires_at, id);

CREATE TABLE telegram_update_checkpoint (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    next_offset BIGINT CHECK (next_offset > 0),
    last_nonempty_at TIMESTAMPTZ,
    lease_owner UUID,
    lease_expires_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT statement_timestamp(),
    CHECK ((next_offset IS NULL) = (last_nonempty_at IS NULL)),
    CHECK ((lease_owner IS NULL) = (lease_expires_at IS NULL))
);
INSERT INTO telegram_update_checkpoint (id) VALUES (1);
