ALTER TABLE financial_transaction
    DROP CONSTRAINT financial_transaction_transaction_type_check,
    ADD CONSTRAINT chk_financial_transaction_type
        CHECK (transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING')),
    ADD CONSTRAINT chk_initial_branch_funding_rail
        CHECK (transaction_type <> 'BRANCH_INITIAL_FUNDING' OR payment_method IS NULL);

ALTER TABLE branch ADD COLUMN creation_transaction_id XID8;

CREATE FUNCTION mark_branch_creation() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        NEW.creation_transaction_id := pg_current_xact_id();
    ELSIF NEW.creation_transaction_id IS DISTINCT FROM OLD.creation_transaction_id THEN
        RAISE EXCEPTION 'Branch creation transaction is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER mark_branch_creation_transaction BEFORE INSERT OR UPDATE ON branch
    FOR EACH ROW EXECUTE FUNCTION mark_branch_creation();

CREATE TABLE branch_initial_funding (
    branch_id UUID PRIMARY KEY REFERENCES branch (id),
    financial_transaction_id UUID NOT NULL UNIQUE REFERENCES financial_transaction (id),
    assignment_id UUID NOT NULL REFERENCES branch_manager_assignment (id),
    branch_name VARCHAR(150) NOT NULL,
    branch_address VARCHAR(255) NOT NULL
);

CREATE TRIGGER guard_branch_initial_funding_insert BEFORE INSERT ON branch_initial_funding
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER immutable_branch_initial_funding BEFORE UPDATE OR DELETE ON branch_initial_funding
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_branch_initial_funding BEFORE TRUNCATE ON branch_initial_funding
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE OR REPLACE FUNCTION guard_branch_movement_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction
        WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
            AND transaction_type = 'BRANCH_INITIAL_FUNDING'
    ) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION protect_initial_funding_event_type() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id
            AND status = 'SUCCESS' AND transaction_type = 'BRANCH_INITIAL_FUNDING'
    ) THEN
        RAISE EXCEPTION 'Branch funding requires a successful allocation event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER validate_branch_initial_funding_type BEFORE INSERT ON branch_initial_funding
    FOR EACH ROW EXECUTE FUNCTION protect_initial_funding_event_type();

CREATE FUNCTION validate_new_active_branch_funding() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM branch_initial_funding WHERE branch_id = NEW.id) THEN
        RAISE EXCEPTION 'An active branch requires initial Central Ledger funding' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER new_active_branch_requires_initial_funding
    AFTER INSERT ON branch DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.status = 'ACTIVE') EXECUTE FUNCTION validate_new_active_branch_funding();

CREATE FUNCTION validate_initial_branch_funding() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    allocation branch_initial_funding%ROWTYPE;
    funding_account UUID;
    central_account UUID;
    branch_balance NUMERIC;
    central_balance NUMERIC;
    total_entries BIGINT;
    matching_entries BIGINT;
BEGIN
    IF NEW.status = 'FAILED' THEN
        IF EXISTS (SELECT 1 FROM central_ledger_movement WHERE financial_transaction_id = NEW.id) THEN
            RAISE EXCEPTION 'Failed branch funding cannot move Central Ledger funds' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    SELECT * INTO allocation FROM branch_initial_funding WHERE financial_transaction_id = NEW.id;
    SELECT p.funding_account_id, a.balance INTO funding_account, branch_balance
    FROM branch_financial_position p JOIN ledger_account a ON a.id = p.funding_account_id
    WHERE p.branch_id = allocation.branch_id AND p.customer_deposit_position = 0;
    SELECT id, balance INTO central_account, central_balance FROM ledger_account
    WHERE account_code = 'CENTRAL_FUNDING' AND account_type = 'ASSET';

    SELECT count(*), count(*) FILTER (WHERE e.amount = NEW.amount AND (
          (e.ledger_account_id = central_account AND e.entry_type = 'CREDIT')
          OR (e.ledger_account_id = funding_account AND e.entry_type = 'DEBIT')
        ))
    INTO total_entries, matching_entries FROM ledger_entry e WHERE e.financial_transaction_id = NEW.id;

    IF allocation.branch_id IS NULL OR branch_balance IS DISTINCT FROM NEW.amount
        OR total_entries <> 2 OR matching_entries <> 2
        OR NOT EXISTS (
            SELECT 1 FROM branch b JOIN branch_manager_assignment a ON a.id = allocation.assignment_id
            WHERE b.id = allocation.branch_id AND b.status = 'ACTIVE' AND a.branch_id = b.id
                AND b.creation_transaction_id = NEW.recording_transaction_id
                AND a.status = 'ACTIVE' AND b.current_manager_id = a.manager_id
                AND b.name = allocation.branch_name AND b.address = allocation.branch_address
        ) OR NOT EXISTS (
            SELECT 1 FROM central_ledger_movement WHERE financial_transaction_id = NEW.id
                AND previous_balance - resulting_balance = NEW.amount AND resulting_balance = central_balance
        ) OR NOT EXISTS (
            SELECT 1 FROM branch_financial_movement WHERE financial_transaction_id = NEW.id
                AND branch_id = allocation.branch_id AND position_type = 'BRANCH_FUNDS' AND direction = 'INCREASE'
                AND previous_position = 0 AND resulting_position = NEW.amount AND amount = NEW.amount
        ) OR (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (
            SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
                AND party_type = 'CENTRAL_LEDGER' AND party_reference = 'CENTRAL_FUNDING'
        ) OR NOT EXISTS (
            SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
                AND party_type = 'BRANCH' AND party_reference = allocation.branch_id::TEXT
        ) OR (SELECT count(*) FROM transaction_party WHERE financial_transaction_id = NEW.id) <> 2 THEN
        RAISE EXCEPTION 'Incomplete or invalid initial branch funding' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_branch_funding_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.transaction_type = 'BRANCH_INITIAL_FUNDING')
    EXECUTE FUNCTION validate_initial_branch_funding();

CREATE INDEX idx_central_ledger_successful_branch_allocations ON financial_transaction (transaction_at, id)
    WHERE status = 'SUCCESS' AND transaction_type = 'BRANCH_INITIAL_FUNDING';
