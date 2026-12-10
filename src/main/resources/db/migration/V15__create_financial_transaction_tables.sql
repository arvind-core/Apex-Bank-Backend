CREATE TABLE financial_transaction (
    id UUID PRIMARY KEY,
    transaction_reference VARCHAR(64) NOT NULL UNIQUE CHECK (btrim(transaction_reference) <> ''),
    transaction_type VARCHAR(40) NOT NULL CHECK (transaction_type IN ('CENTRAL_FUND_INJECTION')),
    status VARCHAR(16) NOT NULL CHECK (status IN ('SUCCESS', 'FAILED')),
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0 AND amount <> 'NaN'::numeric),
    payment_method VARCHAR(32) CHECK (payment_method IS NULL OR btrim(payment_method) <> ''),
    transaction_at TIMESTAMPTZ NOT NULL CHECK (isfinite(transaction_at)),
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at) AND created_at >= transaction_at),
    remark VARCHAR(500),
    failure_reason VARCHAR(500),
    recording_transaction_id XID8 NOT NULL,
    CONSTRAINT chk_financial_transaction_failure_reason CHECK (
        (status = 'SUCCESS' AND failure_reason IS NULL)
        OR (status = 'FAILED' AND failure_reason IS NOT NULL AND btrim(failure_reason) <> '')
    ),
    CONSTRAINT chk_central_fund_injection_rail CHECK (
        transaction_type <> 'CENTRAL_FUND_INJECTION' OR payment_method IS NULL
    )
);

CREATE TABLE transaction_party (
    id UUID PRIMARY KEY,
    financial_transaction_id UUID NOT NULL REFERENCES financial_transaction (id),
    party_type VARCHAR(32) NOT NULL CHECK (
        party_type IN ('ACCOUNT', 'BRANCH', 'CENTRAL_LEDGER', 'EXTERNAL_MERCHANT', 'DEBIT_CARD', 'CREDIT_CARD', 'LOAN')
    ),
    party_reference VARCHAR(128) NOT NULL CHECK (btrim(party_reference) <> ''),
    display_snapshot VARCHAR(160) NOT NULL CHECK (btrim(display_snapshot) <> ''),
    UNIQUE (financial_transaction_id, party_type, party_reference)
);

CREATE FUNCTION mark_financial_transaction_recording() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    NEW.recording_transaction_id := pg_current_xact_id();
    RETURN NEW;
END;
$$;

CREATE FUNCTION guard_financial_effect_insert() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction
        WHERE id = NEW.financial_transaction_id AND recording_transaction_id = pg_current_xact_id()
    ) THEN
        RAISE EXCEPTION 'Financial effects must be inserted by the transaction recording the event'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION reject_financial_history_mutation() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Financial history is immutable' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER mark_financial_transaction_recording
    BEFORE INSERT ON financial_transaction FOR EACH ROW EXECUTE FUNCTION mark_financial_transaction_recording();
CREATE TRIGGER guard_transaction_party_insert
    BEFORE INSERT ON transaction_party FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();

CREATE TRIGGER immutable_financial_transaction
    BEFORE UPDATE OR DELETE ON financial_transaction FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER immutable_transaction_party
    BEFORE UPDATE OR DELETE ON transaction_party FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_financial_transaction
    BEFORE TRUNCATE ON financial_transaction FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_transaction_party
    BEFORE TRUNCATE ON transaction_party FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
