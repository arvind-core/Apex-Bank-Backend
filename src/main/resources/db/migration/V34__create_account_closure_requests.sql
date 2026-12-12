ALTER TABLE bank_configuration
    ADD COLUMN account_closure_request_validity_hours INTEGER CHECK (account_closure_request_validity_hours > 0),
    ADD COLUMN account_closure_cooling_days INTEGER NOT NULL DEFAULT 90 CHECK (account_closure_cooling_days > 0);

CREATE TABLE account_closure_request (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    reason TEXT,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    valid_till TIMESTAMPTZ NOT NULL,
    reviewed_by UUID REFERENCES employee (id),
    reviewed_at TIMESTAMPTZ,
    review_reason TEXT,
    CONSTRAINT fk_closure_request_account_owner FOREIGN KEY (account_id, customer_id)
        REFERENCES account (id, customer_id),
    CONSTRAINT chk_closure_request_deadline CHECK (isfinite(valid_till) AND valid_till > created_at),
    CONSTRAINT chk_closure_request_state CHECK (
        (status = 'PENDING' AND reviewed_by IS NULL AND reviewed_at IS NULL AND review_reason IS NULL)
        OR (status IN ('APPROVED', 'REJECTED') AND reviewed_by IS NOT NULL AND reviewed_at IS NOT NULL
            AND reviewed_at >= created_at AND reviewed_at < valid_till)
    ),
    CONSTRAINT chk_closure_request_reason_lengths CHECK (
        length(reason) <= 500 OR reason IS NULL
    ),
    CONSTRAINT chk_closure_review_reason_lengths CHECK (
        length(review_reason) <= 500 OR review_reason IS NULL
    )
);

CREATE UNIQUE INDEX uk_account_pending_closure_request ON account_closure_request (account_id)
    WHERE status = 'PENDING';
CREATE INDEX idx_closure_request_customer ON account_closure_request (customer_id, created_at DESC, id);
CREATE INDEX idx_closure_request_cleanup ON account_closure_request (valid_till, id);

UPDATE upi u SET status = 'RESERVED', account_id = NULL, updated_at = greatest(u.updated_at, clock_timestamp())
FROM account a
WHERE a.id = u.account_id AND a.status = 'CLOSED' AND u.type = 'DEFAULT_PHONE';
