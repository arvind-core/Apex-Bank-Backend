CREATE SEQUENCE customer_account_number_seq AS BIGINT
    MINVALUE 1 MAXVALUE 999999999999 NO CYCLE;

CREATE TABLE account (
    id UUID PRIMARY KEY,
    account_number VARCHAR(12) NOT NULL UNIQUE
        DEFAULT lpad(nextval('customer_account_number_seq')::TEXT, 12, '0'),
    customer_id UUID NOT NULL REFERENCES customer (id),
    branch_id UUID NOT NULL REFERENCES branch (id),
    account_type VARCHAR(16) NOT NULL,
    balance NUMERIC(19,2) NOT NULL,
    status VARCHAR(16) NOT NULL,
    suspended_until TIMESTAMPTZ,
    closure_cooling_ends_at TIMESTAMPTZ,
    closed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT chk_account_number CHECK (account_number COLLATE "C" ~ '^[0-9]{12}$'),
    CONSTRAINT chk_account_type CHECK (account_type IN ('SAVINGS', 'CURRENT')),
    CONSTRAINT chk_account_balance CHECK (balance >= 0 AND balance <> 'NaN'::NUMERIC),
    CONSTRAINT chk_account_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'CLOSURE_COOLING', 'CLOSED')),
    CONSTRAINT chk_account_timestamp_order CHECK (
        isfinite(created_at) AND isfinite(updated_at) AND updated_at >= created_at
        AND (suspended_until IS NULL OR (isfinite(suspended_until) AND suspended_until > created_at))
        AND (closure_cooling_ends_at IS NULL OR (isfinite(closure_cooling_ends_at) AND closure_cooling_ends_at > created_at))
        AND (closed_at IS NULL OR (isfinite(closed_at) AND closed_at BETWEEN created_at AND updated_at))
    ),
    CONSTRAINT chk_account_lifecycle CHECK (
        (status = 'SUSPENDED') = (suspended_until IS NOT NULL)
        AND (status = 'CLOSURE_COOLING') = (closure_cooling_ends_at IS NOT NULL)
        AND (status = 'CLOSED') = (closed_at IS NOT NULL)
        AND (status <> 'CLOSED' OR balance = 0)
    )
);

ALTER SEQUENCE customer_account_number_seq OWNED BY account.account_number;

CREATE UNIQUE INDEX uk_account_one_non_closed_per_type ON account (customer_id, account_type)
    WHERE status <> 'CLOSED';

CREATE FUNCTION guard_customer_account_identity() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.account_number, NEW.customer_id, NEW.account_type, NEW.created_at)
        IS DISTINCT FROM (OLD.id, OLD.account_number, OLD.customer_id, OLD.account_type, OLD.created_at) THEN
        RAISE EXCEPTION 'Customer account identity is immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.status = 'CLOSED' AND (NEW.status, NEW.closed_at) IS DISTINCT FROM (OLD.status, OLD.closed_at) THEN
        RAISE EXCEPTION 'Final account closure is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION reject_customer_account_removal() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Customer account records are permanent' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER immutable_customer_account_identity
    BEFORE UPDATE ON account FOR EACH ROW EXECUTE FUNCTION guard_customer_account_identity();
CREATE TRIGGER permanent_customer_account
    BEFORE DELETE ON account FOR EACH ROW EXECUTE FUNCTION reject_customer_account_removal();
CREATE TRIGGER permanent_customer_account_table
    BEFORE TRUNCATE ON account FOR EACH STATEMENT EXECUTE FUNCTION reject_customer_account_removal();

-- Check the original amount before PostgreSQL can round it to a column scale.
ALTER TABLE bank_configuration
    ADD COLUMN initial_savings_account_funding NUMERIC,
    ADD COLUMN initial_current_account_funding NUMERIC,
    ADD CONSTRAINT chk_initial_savings_account_funding CHECK (
        initial_savings_account_funding BETWEEN 0.01 AND 99999999999999999.99
        AND initial_savings_account_funding = trunc(initial_savings_account_funding, 2)
    ),
    ADD CONSTRAINT chk_initial_current_account_funding CHECK (
        initial_current_account_funding BETWEEN 0.01 AND 99999999999999999.99
        AND initial_current_account_funding = trunc(initial_current_account_funding, 2)
    );
