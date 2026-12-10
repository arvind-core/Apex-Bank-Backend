CREATE TABLE ledger_account (
    id UUID PRIMARY KEY,
    account_code VARCHAR(64) NOT NULL UNIQUE CHECK (btrim(account_code) <> ''),
    account_name VARCHAR(160) NOT NULL CHECK (btrim(account_name) <> ''),
    account_type VARCHAR(24) NOT NULL CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'INCOME', 'EXPENSE')),
    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'INACTIVE')),
    balance NUMERIC(19,2) NOT NULL CHECK (balance <> 'NaN'::numeric),
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    updated_at TIMESTAMPTZ NOT NULL CHECK (isfinite(updated_at) AND updated_at >= created_at),
    CONSTRAINT chk_central_funding_balance CHECK (account_code <> 'CENTRAL_FUNDING' OR balance >= 0)
);

CREATE TABLE ledger_entry (
    id UUID PRIMARY KEY,
    financial_transaction_id UUID NOT NULL REFERENCES financial_transaction (id),
    ledger_account_id UUID NOT NULL REFERENCES ledger_account (id),
    entry_type VARCHAR(16) NOT NULL CHECK (entry_type IN ('DEBIT', 'CREDIT')),
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0 AND amount <> 'NaN'::numeric),
    entry_at TIMESTAMPTZ NOT NULL CHECK (isfinite(entry_at))
);

CREATE INDEX idx_ledger_entry_transaction ON ledger_entry (financial_transaction_id);
CREATE INDEX idx_ledger_entry_account_date ON ledger_entry (ledger_account_id, entry_at);

CREATE FUNCTION guard_ledger_account_identity() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.id <> OLD.id OR NEW.account_code <> OLD.account_code THEN
        RAISE EXCEPTION 'Ledger account identity is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER immutable_ledger_account_identity
    BEFORE UPDATE ON ledger_account FOR EACH ROW EXECUTE FUNCTION guard_ledger_account_identity();
CREATE TRIGGER guard_ledger_entry_insert
    BEFORE INSERT ON ledger_entry FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER immutable_ledger_entry
    BEFORE UPDATE OR DELETE ON ledger_entry FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_ledger_entry
    BEFORE TRUNCATE ON ledger_entry FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION validate_balanced_financial_transaction() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    event_id UUID;
    outcome VARCHAR(16);
    debit_total NUMERIC;
    credit_total NUMERIC;
BEGIN
    IF TG_TABLE_NAME = 'ledger_entry' THEN
        event_id := NEW.financial_transaction_id;
        SELECT status INTO STRICT outcome FROM financial_transaction WHERE id = event_id;
    ELSE
        event_id := NEW.id;
        outcome := NEW.status;
    END IF;

    SELECT COALESCE(SUM(amount) FILTER (WHERE entry_type = 'DEBIT'), 0),
           COALESCE(SUM(amount) FILTER (WHERE entry_type = 'CREDIT'), 0)
        INTO debit_total, credit_total
        FROM ledger_entry WHERE financial_transaction_id = event_id;
    IF (outcome = 'SUCCESS' AND (debit_total = 0 OR debit_total <> credit_total))
        OR (outcome = 'FAILED' AND (debit_total <> 0 OR credit_total <> 0)) THEN
        RAISE EXCEPTION 'Invalid ledger totals for financial outcome' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER balanced_financial_transaction
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_balanced_financial_transaction();
CREATE CONSTRAINT TRIGGER balanced_ledger_entry
    AFTER INSERT ON ledger_entry DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_balanced_financial_transaction();

INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at)
VALUES
    ('00000000-0000-4000-8000-000000000001', 'CENTRAL_FUNDING', 'Central Ledger', 'ASSET', 'ACTIVE', 0.00,
     statement_timestamp(), statement_timestamp()),
    ('00000000-0000-4000-8000-000000000002', 'SYSTEM_CAPITAL', 'System Capital', 'EQUITY', 'ACTIVE', 0.00,
     statement_timestamp(), statement_timestamp());
