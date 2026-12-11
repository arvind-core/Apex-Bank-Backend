ALTER TABLE employee ADD CONSTRAINT uk_employee_invitation_identity
    UNIQUE (id, user_account_id, user_account_role);

CREATE TABLE employee_invitation (
    reference UUID PRIMARY KEY,
    pending_id UUID NOT NULL,
    employee_id UUID NOT NULL,
    user_account_id UUID NOT NULL,
    employee_role VARCHAR(32) NOT NULL,
    email VARCHAR(254) NOT NULL CHECK (email <> '' AND email = LOWER(email)),
    auth_revision BIGINT NOT NULL CHECK (auth_revision > 0),
    generation BIGINT NOT NULL CHECK (generation > 0),
    secret_digest VARCHAR(64) NOT NULL CHECK (secret_digest ~ '^[0-9a-f]{64}$'),
    issued_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    revoked_at TIMESTAMPTZ,
    CONSTRAINT fk_employee_invitation_identity FOREIGN KEY (employee_id, user_account_id, employee_role)
        REFERENCES employee (id, user_account_id, user_account_role),
    CONSTRAINT uk_employee_invitation_generation UNIQUE (pending_id, generation),
    CONSTRAINT chk_employee_invitation_lifecycle CHECK (
        isfinite(issued_at) AND isfinite(expires_at) AND expires_at > issued_at
        AND expires_at <= issued_at + INTERVAL '24 hours'
        AND (consumed_at IS NULL OR (consumed_at >= issued_at AND consumed_at < expires_at AND revoked_at IS NULL))
        AND (revoked_at IS NULL OR (isfinite(revoked_at) AND revoked_at >= issued_at))
    )
);

-- Expired invitations can be closed before reissue. Pending IDs remain in
-- invitation history after credential establishment removes the pending row.
CREATE UNIQUE INDEX uk_employee_invitation_open
    ON employee_invitation (employee_id) WHERE consumed_at IS NULL AND revoked_at IS NULL;
