CREATE INDEX idx_audit_log_created_at_id ON audit_log (created_at, id);

CREATE TABLE audit_export (
    id UUID PRIMARY KEY,
    requester_id UUID NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    row_count INTEGER NOT NULL CHECK (row_count BETWEEN 0 AND 5000),
    status VARCHAR(8) NOT NULL DEFAULT 'PENDING',
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    lease_until TIMESTAMPTZ,
    failure_code VARCHAR(32),
    CONSTRAINT chk_audit_export_state CHECK (
        (status = 'PENDING' AND failure_code IS NULL
            AND ((attempts = 0 AND lease_until IS NULL) OR (attempts > 0 AND lease_until IS NOT NULL)))
        OR (status = 'READY' AND attempts > 0 AND lease_until IS NULL AND failure_code IS NULL)
        OR (status = 'FAILED' AND attempts > 0 AND lease_until IS NULL AND failure_code IS NOT NULL
            AND failure_code IN ('CSV_LIMIT_EXCEEDED', 'RETRIES_EXHAUSTED'))
    )
);

CREATE INDEX idx_audit_export_expiry ON audit_export (expires_at, id);
CREATE INDEX idx_audit_export_pending ON audit_export (expires_at, id) WHERE status = 'PENDING';

CREATE TABLE audit_export_selection (
    export_id UUID NOT NULL REFERENCES audit_export (id) ON DELETE CASCADE,
    ordinal INTEGER NOT NULL CHECK (ordinal BETWEEN 1 AND 5000),
    audit_log_id UUID NOT NULL REFERENCES audit_log (id),
    PRIMARY KEY (export_id, ordinal)
);

CREATE INDEX idx_audit_export_selection_event ON audit_export_selection (audit_log_id);
