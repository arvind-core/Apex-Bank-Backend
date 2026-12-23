CREATE TABLE payment_quote (
    id UUID PRIMARY KEY,
    user_account_id UUID NOT NULL REFERENCES user_account (id) ON DELETE CASCADE,
    instruction_digest CHAR(64) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    used BOOLEAN NOT NULL DEFAULT FALSE
);

CREATE INDEX idx_payment_quote_expiry ON payment_quote (expires_at, id);
