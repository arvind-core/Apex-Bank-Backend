ALTER TABLE bank_configuration
    ADD COLUMN credit_card_policy JSONB,
    ADD CONSTRAINT chk_credit_card_policy_object CHECK (jsonb_typeof(credit_card_policy) = 'object');

-- Use unconstrained NUMERIC so the database can reject excess precision before rounding.
CREATE DOMAIN credit_card_money AS NUMERIC
    CHECK (VALUE BETWEEN 0 AND 99999999999999999.99 AND VALUE = trunc(VALUE, 2));

CREATE TABLE credit_card (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customer (id),
    issuance_branch_id UUID NOT NULL REFERENCES branch (id),
    number_ciphertext BYTEA NOT NULL CHECK (octet_length(number_ciphertext) = 45),
    number_fingerprint BYTEA NOT NULL UNIQUE CHECK (octet_length(number_fingerprint) = 32),
    last_four VARCHAR(4) NOT NULL CHECK (last_four COLLATE "C" ~ '^[0-9]{4}$'),
    status VARCHAR(16) NOT NULL CHECK (status IN ('ISSUED', 'ACTIVE', 'BLOCKED', 'EXPIRED', 'CLOSED')),
    expires_at TIMESTAMPTZ NOT NULL,
    activated_at TIMESTAMPTZ,
    pin_hash TEXT,
    pin_revision UUID,
    authorization_revision UUID NOT NULL,
    credit_limit credit_card_money NOT NULL CHECK (credit_limit > 0),
    outstanding_amount credit_card_money NOT NULL DEFAULT 0,
    credit_balance credit_card_money NOT NULL DEFAULT 0,
    online_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    international_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    automatic_payment_account_id UUID,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    version BIGINT NOT NULL DEFAULT 0 CHECK (version >= 0),
    CONSTRAINT uk_credit_card_owner UNIQUE (id, customer_id),
    CONSTRAINT uk_credit_card_issuance UNIQUE (id, customer_id, issuance_branch_id),
    CONSTRAINT fk_credit_card_payment_account_owner FOREIGN KEY (automatic_payment_account_id, customer_id)
        REFERENCES account (id, customer_id),
    CONSTRAINT chk_credit_card_credential CHECK (
        (pin_hash IS NULL) = (pin_revision IS NULL)
        AND (pin_hash IS NULL OR starts_with(pin_hash, '$argon2id$'))
        AND (status <> 'ISSUED' OR activated_at IS NULL AND pin_hash IS NULL)
        AND (status NOT IN ('ACTIVE', 'BLOCKED') OR activated_at IS NOT NULL)
    ),
    CONSTRAINT chk_credit_card_dates CHECK (
        isfinite(created_at) AND isfinite(updated_at) AND isfinite(expires_at)
        AND expires_at > created_at AND updated_at >= created_at
        AND (activated_at IS NULL OR (
            activated_at BETWEEN created_at AND updated_at AND activated_at < expires_at
        ))
    )
);

CREATE INDEX ix_credit_card_customer ON credit_card (customer_id, created_at DESC, id);
CREATE INDEX ix_credit_card_payment_account ON credit_card (automatic_payment_account_id)
    WHERE automatic_payment_account_id IS NOT NULL;
CREATE INDEX ix_credit_card_expiry ON credit_card (expires_at, id)
    WHERE status IN ('ISSUED', 'ACTIVE', 'BLOCKED');

CREATE TABLE credit_card_application (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customer (id),
    branch_id UUID NOT NULL REFERENCES branch (id),
    submitted_trust_score INTEGER NOT NULL CHECK (submitted_trust_score BETWEEN 1 AND 100),
    submitted_age INTEGER NOT NULL CHECK (submitted_age >= 0),
    status VARCHAR(16) NOT NULL CHECK (status IN ('APPLICATION', 'APPROVED', 'REJECTED', 'EXPIRED')),
    valid_till TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    reviewed_at TIMESTAMPTZ,
    reviewed_by UUID REFERENCES employee (id),
    review_reason VARCHAR(500),
    approved_limit credit_card_money CHECK (approved_limit > 0),
    issued_card_id UUID UNIQUE,
    CONSTRAINT fk_credit_card_application_issued_card FOREIGN KEY (issued_card_id, customer_id, branch_id)
        REFERENCES credit_card (id, customer_id, issuance_branch_id),
    CONSTRAINT chk_credit_card_application_dates CHECK (
        isfinite(created_at) AND isfinite(valid_till) AND created_at < valid_till
        AND (reviewed_at IS NULL OR reviewed_at >= created_at AND reviewed_at < valid_till)
    ),
    CONSTRAINT chk_credit_card_application_decision CHECK (
        (status IN ('APPROVED', 'REJECTED')) = (reviewed_at IS NOT NULL)
        AND (reviewed_at IS NULL) = (reviewed_by IS NULL)
        AND (reviewed_at IS NOT NULL OR review_reason IS NULL)
        AND (status = 'APPROVED') = (issued_card_id IS NOT NULL)
        AND (issued_card_id IS NULL) = (approved_limit IS NULL)
    )
);

CREATE UNIQUE INDEX uk_credit_card_application_pending ON credit_card_application (customer_id)
    WHERE status = 'APPLICATION';
CREATE INDEX ix_credit_card_application_branch ON credit_card_application (branch_id, created_at DESC, id);
CREATE INDEX ix_credit_card_application_customer ON credit_card_application (customer_id, created_at DESC, id);
CREATE INDEX ix_credit_card_application_expiry ON credit_card_application (valid_till, id)
    WHERE status = 'APPLICATION';

ALTER TABLE card_limit_request
    ALTER COLUMN debit_card_id DROP NOT NULL,
    ALTER COLUMN account_id DROP NOT NULL,
    DROP CONSTRAINT chk_card_limit_request_type,
    ADD COLUMN credit_card_id UUID,
    ADD COLUMN request_reason VARCHAR(500),
    ADD CONSTRAINT fk_card_limit_request_credit_card FOREIGN KEY (credit_card_id, customer_id, submitted_branch_id)
        REFERENCES credit_card (id, customer_id, issuance_branch_id),
    ADD CONSTRAINT chk_card_limit_request_type CHECK (
        (credit_card_id IS NULL AND debit_card_id IS NOT NULL AND account_id IS NOT NULL
            AND limit_type IN ('DOMESTIC_PER_TRANSACTION', 'DOMESTIC_MONTHLY',
                'INTERNATIONAL_PER_TRANSACTION', 'INTERNATIONAL_MONTHLY'))
        OR (credit_card_id IS NOT NULL AND debit_card_id IS NULL AND account_id IS NULL
            AND limit_type = 'CREDIT')
    );

CREATE UNIQUE INDEX uk_card_limit_request_pending_credit ON card_limit_request (credit_card_id)
    WHERE status = 'PENDING' AND credit_card_id IS NOT NULL;
CREATE INDEX ix_card_limit_request_credit ON card_limit_request (credit_card_id, created_at DESC, id)
    WHERE credit_card_id IS NOT NULL;
CREATE INDEX ix_card_limit_request_credit_branch ON card_limit_request (submitted_branch_id, created_at DESC, id)
    WHERE credit_card_id IS NOT NULL;

CREATE TABLE credit_card_billing_cycle (
    id UUID PRIMARY KEY,
    credit_card_id UUID NOT NULL REFERENCES credit_card (id),
    cycle_start_date DATE NOT NULL,
    cycle_end_date DATE NOT NULL,
    due_date DATE NOT NULL,
    status VARCHAR(16) NOT NULL CHECK (status IN ('OPEN', 'BILLED', 'PARTIAL', 'PAID', 'OVERDUE', 'CLOSED')),
    opening_outstanding credit_card_money NOT NULL DEFAULT 0,
    spending credit_card_money NOT NULL DEFAULT 0,
    closing_outstanding credit_card_money,
    minimum_due credit_card_money,
    paid_amount credit_card_money NOT NULL DEFAULT 0,
    interest_amount credit_card_money NOT NULL DEFAULT 0,
    fee_amount credit_card_money NOT NULL DEFAULT 0,
    remaining_principal credit_card_money NOT NULL DEFAULT 0,
    remaining_charges credit_card_money NOT NULL DEFAULT 0,
    billed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    CONSTRAINT uk_credit_card_cycle_owner UNIQUE (id, credit_card_id),
    CONSTRAINT uk_credit_card_cycle_start UNIQUE (credit_card_id, cycle_start_date),
    CONSTRAINT chk_credit_card_cycle_dates CHECK (
        isfinite(cycle_start_date) AND isfinite(cycle_end_date) AND isfinite(due_date)
        AND cycle_start_date < cycle_end_date AND cycle_end_date < due_date
        AND (billed_at IS NULL OR isfinite(billed_at) AND billed_at >= created_at)
    ),
    CONSTRAINT chk_credit_card_cycle_statement CHECK (
        (billed_at IS NULL AND status IN ('OPEN', 'CLOSED') AND closing_outstanding IS NULL AND minimum_due IS NULL)
        OR (billed_at IS NOT NULL AND status IN ('BILLED', 'PARTIAL', 'PAID', 'OVERDUE')
            AND closing_outstanding IS NOT NULL AND minimum_due IS NOT NULL AND minimum_due <= closing_outstanding
            AND remaining_principal + remaining_charges <= closing_outstanding
            AND paid_amount <= closing_outstanding)
    )
);

CREATE UNIQUE INDEX uk_credit_card_cycle_open ON credit_card_billing_cycle (credit_card_id) WHERE status = 'OPEN';
CREATE INDEX ix_credit_card_cycle_due ON credit_card_billing_cycle (due_date, id) WHERE billed_at IS NOT NULL;

CREATE FUNCTION guard_credit_card_identity() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.customer_id, NEW.issuance_branch_id, NEW.created_at)
        IS DISTINCT FROM (OLD.id, OLD.customer_id, OLD.issuance_branch_id, OLD.created_at)
        OR (OLD.status = 'CLOSED' AND NEW.status <> 'CLOSED')
        OR (OLD.status = 'EXPIRED' AND NEW.status NOT IN ('EXPIRED', 'CLOSED')) THEN
        RAISE EXCEPTION 'Credit card identity or lifecycle is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER immutable_credit_card_identity
    BEFORE UPDATE ON credit_card FOR EACH ROW EXECUTE FUNCTION guard_credit_card_identity();
CREATE TRIGGER permanent_credit_card
    BEFORE DELETE ON credit_card FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER prevent_credit_card_truncate
    BEFORE TRUNCATE ON credit_card FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION guard_credit_card_cycle_statement() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.credit_card_id, NEW.cycle_start_date, NEW.cycle_end_date, NEW.due_date,
            NEW.opening_outstanding, NEW.created_at)
        IS DISTINCT FROM (OLD.id, OLD.credit_card_id, OLD.cycle_start_date, OLD.cycle_end_date, OLD.due_date,
            OLD.opening_outstanding, OLD.created_at)
        OR (OLD.billed_at IS NOT NULL AND
            (NEW.billed_at, NEW.spending, NEW.closing_outstanding, NEW.minimum_due, NEW.interest_amount, NEW.fee_amount)
            IS DISTINCT FROM
            (OLD.billed_at, OLD.spending, OLD.closing_outstanding, OLD.minimum_due, OLD.interest_amount, OLD.fee_amount)) THEN
        RAISE EXCEPTION 'Credit card cycle dates and billed statements are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER immutable_credit_card_statement
    BEFORE UPDATE ON credit_card_billing_cycle FOR EACH ROW EXECUTE FUNCTION guard_credit_card_cycle_statement();
CREATE TRIGGER permanent_credit_card_cycle
    BEFORE DELETE ON credit_card_billing_cycle FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER prevent_credit_card_cycle_truncate
    BEFORE TRUNCATE ON credit_card_billing_cycle FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
