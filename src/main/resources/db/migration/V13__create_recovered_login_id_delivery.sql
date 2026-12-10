CREATE TABLE recovered_login_id_delivery (
    challenge_id UUID PRIMARY KEY REFERENCES otp_challenge (id) ON DELETE CASCADE,
    user_account_id UUID NOT NULL REFERENCES user_account (id),
    auth_revision BIGINT NOT NULL CHECK (auth_revision > 0),
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL CHECK (expires_at > created_at),
    next_attempt_at TIMESTAMPTZ NOT NULL,
    attempt_count SMALLINT NOT NULL DEFAULT 0 CHECK (attempt_count BETWEEN 0 AND 3),
    lease_token UUID,
    completed_at TIMESTAMPTZ,
    CHECK (completed_at IS NULL OR lease_token IS NULL)
);

CREATE INDEX idx_recovered_login_id_delivery_ready
    ON recovered_login_id_delivery (next_attempt_at, challenge_id)
    WHERE completed_at IS NULL AND attempt_count < 3;

CREATE INDEX idx_recovered_login_id_delivery_expiry
    ON recovered_login_id_delivery (expires_at, challenge_id);
