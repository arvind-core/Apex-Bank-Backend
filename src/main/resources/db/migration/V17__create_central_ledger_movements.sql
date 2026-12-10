CREATE TABLE central_ledger_movement (
    financial_transaction_id UUID PRIMARY KEY REFERENCES financial_transaction (id),
    previous_balance NUMERIC(19,2) NOT NULL CHECK (
        previous_balance >= 0 AND previous_balance <> 'NaN'::numeric
    ),
    resulting_balance NUMERIC(19,2) NOT NULL CHECK (
        resulting_balance >= 0 AND resulting_balance <> 'NaN'::numeric
    ),
    CONSTRAINT chk_central_ledger_movement_change CHECK (previous_balance <> resulting_balance)
);

CREATE TRIGGER guard_central_ledger_movement_insert
    BEFORE INSERT ON central_ledger_movement FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER immutable_central_ledger_movement
    BEFORE UPDATE OR DELETE ON central_ledger_movement FOR EACH ROW
    EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_central_ledger_movement
    BEFORE TRUNCATE ON central_ledger_movement FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION validate_central_fund_injection() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    event_id UUID;
    event financial_transaction%ROWTYPE;
    entry_count BIGINT;
    fund_debits BIGINT;
    capital_credits BIGINT;
BEGIN
    IF TG_TABLE_NAME = 'financial_transaction' THEN
        event_id := NEW.id;
    ELSE
        event_id := NEW.financial_transaction_id;
    END IF;
    SELECT * INTO STRICT event FROM financial_transaction WHERE id = event_id;
    IF event.transaction_type <> 'CENTRAL_FUND_INJECTION' THEN
        RETURN NEW;
    END IF;
    IF event.status = 'FAILED' THEN
        IF EXISTS (SELECT 1 FROM central_ledger_movement WHERE financial_transaction_id = event_id) THEN
            RAISE EXCEPTION 'Failed financial events cannot move Central Ledger funds' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    SELECT count(*),
           count(*) FILTER (WHERE a.account_code = 'CENTRAL_FUNDING' AND a.account_type = 'ASSET'
                            AND e.entry_type = 'DEBIT' AND e.amount = event.amount),
           count(*) FILTER (WHERE a.account_code = 'SYSTEM_CAPITAL' AND a.account_type = 'EQUITY'
                            AND e.entry_type = 'CREDIT' AND e.amount = event.amount)
        INTO entry_count, fund_debits, capital_credits
        FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
        WHERE e.financial_transaction_id = event_id;
    IF entry_count <> 2 OR fund_debits <> 1 OR capital_credits <> 1
       OR event.remark IS NULL OR btrim(event.remark) = ''
       OR NOT EXISTS (
            SELECT 1 FROM transaction_party
            WHERE financial_transaction_id = event_id AND party_type = 'CENTRAL_LEDGER'
              AND party_reference = 'CENTRAL_FUNDING'
       )
       OR NOT EXISTS (
            SELECT 1 FROM central_ledger_movement
            WHERE financial_transaction_id = event_id AND resulting_balance - previous_balance = event.amount
       ) THEN
        RAISE EXCEPTION 'Incomplete or invalid Central Ledger injection' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER central_fund_injection_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_central_fund_injection();
CREATE CONSTRAINT TRIGGER central_fund_injection_entry
    AFTER INSERT ON ledger_entry DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_central_fund_injection();
CREATE CONSTRAINT TRIGGER central_fund_injection_movement
    AFTER INSERT ON central_ledger_movement DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_central_fund_injection();
