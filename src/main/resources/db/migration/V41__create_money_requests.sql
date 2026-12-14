ALTER TABLE bank_configuration
    ADD COLUMN money_request_validity_hours INTEGER CHECK (money_request_validity_hours > 0);

ALTER TABLE idempotency_record
    ADD COLUMN result_snapshot TEXT,
    ADD CONSTRAINT chk_idempotency_result_snapshot CHECK (
        result_snapshot IS NULL OR (status = 'COMPLETED' AND btrim(result_snapshot) <> '')
    );

ALTER TABLE upi ADD CONSTRAINT uk_upi_id_customer UNIQUE (id, customer_id);

CREATE TABLE money_request (
    id UUID PRIMARY KEY,
    requester_customer_id UUID NOT NULL,
    payer_customer_id UUID NOT NULL REFERENCES customer (id),
    requester_account_id UUID NOT NULL,
    requester_upi_id UUID,
    requester_upi_snapshot VARCHAR(94) NOT NULL CHECK (btrim(requester_upi_snapshot) <> ''),
    requester_account_number_snapshot VARCHAR(12) NOT NULL
        CHECK (requester_account_number_snapshot COLLATE "C" ~ '^[0-9]{12}$'),
    requester_display_name_snapshot VARCHAR(150) NOT NULL CHECK (btrim(requester_display_name_snapshot) <> ''),
    payer_upi_snapshot VARCHAR(94) NOT NULL CHECK (btrim(payer_upi_snapshot) <> ''),
    payer_display_name_snapshot VARCHAR(150) NOT NULL CHECK (btrim(payer_display_name_snapshot) <> ''),
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0 AND amount <> 'NaN'::numeric),
    remark VARCHAR(500) CHECK (remark IS NULL OR btrim(remark) <> ''),
    status VARCHAR(16) NOT NULL CHECK (status = 'PENDING'),
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    valid_till TIMESTAMPTZ NOT NULL CHECK (isfinite(valid_till) AND valid_till > created_at),
    CONSTRAINT chk_money_request_distinct_customers CHECK (requester_customer_id <> payer_customer_id),
    CONSTRAINT fk_money_request_requester_account FOREIGN KEY (requester_account_id, requester_customer_id)
        REFERENCES account (id, customer_id),
    CONSTRAINT fk_money_request_requester_upi FOREIGN KEY (requester_upi_id, requester_customer_id)
        REFERENCES upi (id, customer_id) ON DELETE SET NULL (requester_upi_id)
);

CREATE INDEX idx_money_request_outgoing ON money_request (requester_customer_id, created_at DESC, id DESC);
CREATE INDEX idx_money_request_incoming ON money_request (payer_customer_id, created_at DESC, id DESC);
CREATE INDEX idx_money_request_expiry ON money_request (valid_till, id);
CREATE INDEX idx_money_request_upi ON money_request (requester_upi_id) WHERE requester_upi_id IS NOT NULL;
