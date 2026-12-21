ALTER TABLE statement_object
    ADD COLUMN storage_account VARCHAR(32) CHECK (storage_account ~ '^[0-9a-f]{32}$'),
    ADD COLUMN storage_bucket VARCHAR(63) CHECK (storage_bucket ~ '^[a-z0-9][a-z0-9-]{1,61}[a-z0-9]$'),
    ADD COLUMN expected_size INTEGER CHECK (expected_size BETWEEN 1 AND 4194304),
    ADD CONSTRAINT chk_statement_object_destination CHECK (
        (storage_account IS NULL) = (storage_bucket IS NULL)
        AND (storage_account IS NULL) = (expected_size IS NULL)
        AND (expected_size IS NULL OR byte_count IS NULL OR expected_size = byte_count)
    );

ALTER TABLE statement_request
    ADD COLUMN delivery_attempts INTEGER NOT NULL DEFAULT 0 CHECK (delivery_attempts BETWEEN 0 AND 3);

ALTER TABLE statement_resend
    ADD COLUMN submission_started BOOLEAN NOT NULL DEFAULT FALSE,
    ADD CONSTRAINT chk_statement_resend_submission CHECK (NOT submission_started OR status = 'SENDING');

-- Preserve the uncertain outcome of any V90 lease that could already have submitted a resend.
UPDATE statement_resend SET submission_started = TRUE WHERE status = 'SENDING';

CREATE INDEX ix_statement_resend_requested ON statement_resend (request_id, created_at DESC);
