ALTER TABLE debit_card ADD CONSTRAINT uk_debit_card_account_reference UNIQUE (id, account_id);

CREATE TABLE card_limit_request (
    id UUID PRIMARY KEY,
    debit_card_id UUID NOT NULL,
    account_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    submitted_branch_id UUID NOT NULL REFERENCES branch (id),
    limit_type VARCHAR(32) NOT NULL,
    previous_limit NUMERIC NOT NULL,
    requested_limit NUMERIC NOT NULL,
    approved_limit NUMERIC,
    status VARCHAR(16) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    valid_till TIMESTAMPTZ NOT NULL,
    reviewed_by UUID REFERENCES employee (id),
    reviewed_branch_id UUID REFERENCES branch (id),
    reviewed_at TIMESTAMPTZ,
    review_reason VARCHAR(500),
    CONSTRAINT fk_card_limit_request_debit_card FOREIGN KEY (debit_card_id, account_id)
        REFERENCES debit_card (id, account_id),
    CONSTRAINT fk_card_limit_request_owner FOREIGN KEY (account_id, customer_id)
        REFERENCES account (id, customer_id),
    CONSTRAINT chk_card_limit_request_type CHECK (limit_type IN (
        'DOMESTIC_PER_TRANSACTION', 'DOMESTIC_MONTHLY', 'INTERNATIONAL_PER_TRANSACTION', 'INTERNATIONAL_MONTHLY'
    )),
    CONSTRAINT chk_card_limit_request_amount CHECK (
        previous_limit >= 0 AND previous_limit < requested_limit AND requested_limit <= 99999999999999999.99
        AND previous_limit = trunc(previous_limit, 2) AND requested_limit = trunc(requested_limit, 2)
        AND (approved_limit IS NULL OR (
            approved_limit > previous_limit AND approved_limit <= requested_limit
            AND approved_limit = trunc(approved_limit, 2)
        ))
    ),
    CONSTRAINT chk_card_limit_request_deadline CHECK (
        isfinite(created_at) AND isfinite(valid_till) AND valid_till > created_at
    ),
    CONSTRAINT chk_card_limit_request_decision CHECK (
        (status IN ('PENDING', 'EXPIRED', 'INVALIDATED') AND reviewed_by IS NULL
            AND reviewed_branch_id IS NULL AND reviewed_at IS NULL AND review_reason IS NULL AND approved_limit IS NULL)
        OR (status IN ('APPROVED', 'REJECTED') AND reviewed_by IS NOT NULL AND reviewed_branch_id IS NOT NULL
            AND reviewed_at IS NOT NULL AND reviewed_at >= created_at AND reviewed_at < valid_till
            AND (status = 'APPROVED') = (approved_limit IS NOT NULL))
    )
);

CREATE UNIQUE INDEX uk_card_limit_request_pending ON card_limit_request (debit_card_id, limit_type)
    WHERE status = 'PENDING';
CREATE INDEX ix_card_limit_request_account ON card_limit_request (account_id, created_at DESC, id);
CREATE INDEX ix_card_limit_request_card ON card_limit_request (debit_card_id, created_at DESC, id);
CREATE INDEX ix_card_limit_request_pending_expiry ON card_limit_request (valid_till, id)
    WHERE status = 'PENDING';
