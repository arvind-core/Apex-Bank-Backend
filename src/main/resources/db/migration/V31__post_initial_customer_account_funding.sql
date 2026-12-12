ALTER TABLE financial_transaction
    DROP CONSTRAINT chk_financial_transaction_type,
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING')
    ),
    ADD CONSTRAINT chk_initial_account_funding_rail
        CHECK (transaction_type <> 'ACCOUNT_INITIAL_FUNDING' OR payment_method IS NULL);

CREATE UNIQUE INDEX uk_account_opening_per_recording_transaction
    ON financial_transaction (recording_transaction_id) WHERE transaction_type = 'ACCOUNT_INITIAL_FUNDING';

CREATE INDEX idx_central_ledger_successful_account_funding ON financial_transaction (transaction_at, id)
    WHERE status = 'SUCCESS' AND transaction_type = 'ACCOUNT_INITIAL_FUNDING';

ALTER TABLE ledger_account
    DROP CONSTRAINT uk_ledger_account_branch,
    DROP CONSTRAINT chk_ledger_branch_funding_account,
    ADD CONSTRAINT uk_ledger_account_id_code UNIQUE (id, account_code),
    ADD CONSTRAINT chk_ledger_branch_scoped_account CHECK (
        (branch_id IS NULL
            AND account_code NOT LIKE 'BRANCH_FUNDS:%'
            AND account_code NOT LIKE 'CUSTOMER_DEPOSIT_BACKING:%'
            AND account_code NOT LIKE 'CUSTOMER_DEPOSIT_LIABILITY:%'
            AND (account_code <> 'ACCOUNT_OPENING_EXPENSE' OR (account_type = 'EXPENSE' AND balance >= 0)))
        OR (branch_id IS NOT NULL AND balance >= 0 AND (
            (account_code = 'BRANCH_FUNDS:' || branch_id::TEXT AND account_type = 'ASSET')
            OR (account_code = 'CUSTOMER_DEPOSIT_BACKING:' || branch_id::TEXT AND account_type = 'ASSET')
            OR (account_code = 'CUSTOMER_DEPOSIT_LIABILITY:' || branch_id::TEXT AND account_type = 'LIABILITY')
        ))
    );

-- Additional ledger accounts for a branch cannot replace its operating asset.
ALTER TABLE branch_financial_position
    ADD COLUMN funding_account_code VARCHAR(64) GENERATED ALWAYS AS ('BRANCH_FUNDS:' || branch_id::TEXT) STORED,
    ADD CONSTRAINT fk_branch_position_funding_account_code
        FOREIGN KEY (funding_account_id, funding_account_code) REFERENCES ledger_account (id, account_code);

INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at)
VALUES ('00000000-0000-4000-8000-000000000003', 'ACCOUNT_OPENING_EXPENSE', 'Account Opening Expense',
        'EXPENSE', 'ACTIVE', 0, statement_timestamp(), statement_timestamp());

-- Stamp actual balance writes so an opening cannot journal a movement it never applied.
ALTER TABLE ledger_account ADD COLUMN balance_change_transaction_id XID8;

CREATE FUNCTION mark_ledger_balance_change() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        NEW.balance_change_transaction_id := NULL;
    ELSIF NEW.balance IS DISTINCT FROM OLD.balance THEN
        NEW.balance_change_transaction_id := pg_current_xact_id();
    ELSE
        NEW.balance_change_transaction_id := OLD.balance_change_transaction_id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER mark_ledger_balance_change_transaction BEFORE INSERT OR UPDATE ON ledger_account
    FOR EACH ROW EXECUTE FUNCTION mark_ledger_balance_change();

ALTER TABLE account ADD COLUMN creation_transaction_id XID8;

CREATE INDEX idx_account_creation_transaction ON account (creation_transaction_id)
    WHERE creation_transaction_id IS NOT NULL;

CREATE FUNCTION mark_customer_account_creation() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.balance <> 0 THEN
            RAISE EXCEPTION 'A customer account must open at zero' USING ERRCODE = '23514';
        END IF;
        NEW.creation_transaction_id := pg_current_xact_id();
    ELSIF NEW.creation_transaction_id IS DISTINCT FROM OLD.creation_transaction_id THEN
        RAISE EXCEPTION 'Account creation transaction is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER mark_customer_account_creation_transaction BEFORE INSERT OR UPDATE ON account
    FOR EACH ROW EXECUTE FUNCTION mark_customer_account_creation();

CREATE TABLE account_opening_funding (
    financial_transaction_id UUID PRIMARY KEY REFERENCES financial_transaction (id),
    account_id UUID UNIQUE REFERENCES account (id),
    customer_id UUID NOT NULL REFERENCES customer (id),
    branch_id UUID NOT NULL REFERENCES branch (id)
);

CREATE FUNCTION guard_account_opening_funding_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id
            AND transaction_type = 'ACCOUNT_INITIAL_FUNDING'
            AND (status = 'SUCCESS') = (NEW.account_id IS NOT NULL)
    ) THEN
        RAISE EXCEPTION 'Invalid account opening funding reference' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_account_opening_funding_recording BEFORE INSERT ON account_opening_funding
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER validate_account_opening_funding_type BEFORE INSERT ON account_opening_funding
    FOR EACH ROW EXECUTE FUNCTION guard_account_opening_funding_event();
CREATE TRIGGER immutable_account_opening_funding BEFORE UPDATE OR DELETE ON account_opening_funding
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_account_opening_funding BEFORE TRUNCATE ON account_opening_funding
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE TABLE transaction_account_effect (
    id UUID PRIMARY KEY,
    financial_transaction_id UUID NOT NULL REFERENCES financial_transaction (id),
    account_id UUID NOT NULL REFERENCES account (id),
    direction VARCHAR(16) NOT NULL CHECK (direction IN ('DEBIT', 'CREDIT')),
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0 AND amount <> 'NaN'::NUMERIC),
    previous_balance NUMERIC(19,2) NOT NULL CHECK (previous_balance >= 0 AND previous_balance <> 'NaN'::NUMERIC),
    resulting_balance NUMERIC(19,2) NOT NULL CHECK (resulting_balance >= 0 AND resulting_balance <> 'NaN'::NUMERIC),
    CONSTRAINT uk_transaction_account_effect UNIQUE (financial_transaction_id, account_id),
    CONSTRAINT chk_transaction_account_effect_delta CHECK (
        resulting_balance - previous_balance = CASE WHEN direction = 'CREDIT' THEN amount ELSE -amount END
    )
);

CREATE INDEX idx_transaction_account_effect_account ON transaction_account_effect (account_id);

CREATE FUNCTION guard_transaction_account_effect_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id
            AND transaction_type = 'ACCOUNT_INITIAL_FUNDING' AND status = 'SUCCESS'
    ) THEN
        RAISE EXCEPTION 'Financial event cannot change a customer account balance' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_transaction_account_effect_recording BEFORE INSERT ON transaction_account_effect
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER validate_transaction_account_effect_event BEFORE INSERT ON transaction_account_effect
    FOR EACH ROW EXECUTE FUNCTION guard_transaction_account_effect_event();
CREATE TRIGGER immutable_transaction_account_effect BEFORE UPDATE OR DELETE ON transaction_account_effect
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_transaction_account_effect BEFORE TRUNCATE ON transaction_account_effect
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE OR REPLACE FUNCTION guard_branch_movement_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction
        WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
            AND ((transaction_type = 'BRANCH_INITIAL_FUNDING' AND NEW.position_type = 'BRANCH_FUNDS')
                OR (transaction_type = 'ACCOUNT_INITIAL_FUNDING' AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))
    ) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION validate_initial_account_funding() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    opening account_opening_funding%ROWTYPE;
    central_balance NUMERIC;
    branch_deposits NUMERIC;
    number_snapshot TEXT;
    branch_name_snapshot TEXT;
    matching_entries BIGINT;
    total_entries BIGINT;
    distinct_accounts BIGINT;
BEGIN
    SELECT * INTO opening FROM account_opening_funding WHERE financial_transaction_id = NEW.id;
    SELECT name INTO branch_name_snapshot FROM branch WHERE id = opening.branch_id AND status = 'ACTIVE';
    SELECT balance INTO central_balance FROM ledger_account
        WHERE account_code = 'CENTRAL_FUNDING' AND account_type = 'ASSET' AND status = 'ACTIVE';

    IF opening.financial_transaction_id IS NULL OR branch_name_snapshot IS NULL OR central_balance IS NULL
        OR NOT EXISTS (
            SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
                AND party_type = 'CENTRAL_LEDGER' AND party_reference = 'CENTRAL_FUNDING'
        ) OR NOT EXISTS (
            SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
                AND party_type = 'BRANCH' AND party_reference = opening.branch_id::TEXT
                AND display_snapshot = branch_name_snapshot
        ) THEN
        RAISE EXCEPTION 'Initial account funding requires its opening context and parties' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'FAILED' THEN
        IF opening.account_id IS NOT NULL OR NEW.failure_reason <> 'INSUFFICIENT_CENTRAL_LEDGER_FUNDS'
            OR central_balance >= NEW.amount
            OR EXISTS (SELECT 1 FROM account WHERE creation_transaction_id = NEW.recording_transaction_id)
            OR EXISTS (SELECT 1 FROM central_ledger_movement WHERE financial_transaction_id = NEW.id)
            OR (SELECT count(*) FROM transaction_party WHERE financial_transaction_id = NEW.id) <> 2 THEN
            RAISE EXCEPTION 'Invalid failed account funding outcome' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    SELECT account_number INTO number_snapshot FROM account
        WHERE id = opening.account_id AND customer_id = opening.customer_id AND branch_id = opening.branch_id
            AND creation_transaction_id = NEW.recording_transaction_id AND status = 'ACTIVE' AND balance = NEW.amount;

    SELECT customer_deposit_position INTO branch_deposits FROM branch_financial_position WHERE branch_id = opening.branch_id;

    SELECT count(*), count(DISTINCT e.ledger_account_id),
        count(*) FILTER (WHERE e.amount = NEW.amount AND a.status = 'ACTIVE'
            AND a.balance_change_transaction_id = NEW.recording_transaction_id AND (
            (a.account_code = 'CENTRAL_FUNDING' AND e.entry_type = 'CREDIT')
            OR (a.account_code = 'ACCOUNT_OPENING_EXPENSE' AND e.entry_type = 'DEBIT')
            OR (a.account_code = 'CUSTOMER_DEPOSIT_BACKING:' || opening.branch_id::TEXT
                AND e.entry_type = 'DEBIT' AND a.balance = branch_deposits)
            OR (a.account_code = 'CUSTOMER_DEPOSIT_LIABILITY:' || opening.branch_id::TEXT
                AND e.entry_type = 'CREDIT' AND a.balance = branch_deposits)
        ))
    INTO total_entries, distinct_accounts, matching_entries
    FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
    WHERE e.financial_transaction_id = NEW.id;

    IF number_snapshot IS NULL OR total_entries <> 4 OR distinct_accounts <> 4 OR matching_entries <> 4
        OR NOT EXISTS (
            SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
                AND party_type = 'ACCOUNT' AND party_reference = opening.account_id::TEXT
                AND display_snapshot = number_snapshot
        )
        OR (SELECT count(*) FROM transaction_party WHERE financial_transaction_id = NEW.id) <> 3
        OR NOT EXISTS (
            SELECT 1 FROM central_ledger_movement WHERE financial_transaction_id = NEW.id
                AND previous_balance - resulting_balance = NEW.amount AND resulting_balance = central_balance
        ) OR NOT EXISTS (
            SELECT 1 FROM branch_financial_movement WHERE financial_transaction_id = NEW.id
                AND branch_id = opening.branch_id AND position_type = 'CUSTOMER_DEPOSIT_POSITION'
                AND direction = 'INCREASE' AND amount = NEW.amount AND resulting_position = branch_deposits
        ) OR (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (
            SELECT 1 FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
                AND account_id = opening.account_id AND direction = 'CREDIT' AND amount = NEW.amount
                AND previous_balance = 0 AND resulting_balance = NEW.amount
        ) OR (SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = NEW.id) <> 1 THEN
        RAISE EXCEPTION 'Incomplete or invalid initial account funding' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_account_funding_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.transaction_type = 'ACCOUNT_INITIAL_FUNDING')
    EXECUTE FUNCTION validate_initial_account_funding();

CREATE FUNCTION validate_customer_account_balance_change() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM transaction_account_effect e JOIN financial_transaction f ON f.id = e.financial_transaction_id
        WHERE e.account_id = NEW.id AND f.recording_transaction_id = pg_current_xact_id()
            AND e.previous_balance = OLD.balance AND e.resulting_balance = NEW.balance
    ) THEN
        RAISE EXCEPTION 'Customer balance change requires a matching account effect' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_customer_account_balance_change
    AFTER UPDATE OF balance ON account DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance)
    EXECUTE FUNCTION validate_customer_account_balance_change();

CREATE FUNCTION validate_branch_customer_deposit_change() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM branch_financial_movement m JOIN financial_transaction f ON f.id = m.financial_transaction_id
        WHERE m.branch_id = NEW.branch_id AND f.recording_transaction_id = pg_current_xact_id()
            AND m.position_type = 'CUSTOMER_DEPOSIT_POSITION'
            AND m.previous_position = OLD.customer_deposit_position AND m.resulting_position = NEW.customer_deposit_position
    ) THEN
        RAISE EXCEPTION 'Branch deposit change requires a matching branch movement' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_branch_customer_deposit_change
    AFTER UPDATE OF customer_deposit_position ON branch_financial_position DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.customer_deposit_position IS DISTINCT FROM NEW.customer_deposit_position)
    EXECUTE FUNCTION validate_branch_customer_deposit_change();

-- Account opening is one operation per transaction. Reconcile every ledger balance
-- change it makes with its journal, even if the attempted change targets a different position.
CREATE FUNCTION validate_account_opening_ledger_change() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
DECLARE
    opening_event UUID;
BEGIN
    SELECT id INTO opening_event FROM financial_transaction
        WHERE transaction_type = 'ACCOUNT_INITIAL_FUNDING' AND recording_transaction_id = pg_current_xact_id();
    IF opening_event IS NOT NULL AND (
        OLD.balance_change_transaction_id = pg_current_xact_id()
        OR NOT EXISTS (
            SELECT 1 FROM ledger_entry WHERE financial_transaction_id = opening_event AND ledger_account_id = NEW.id
                AND NEW.balance - OLD.balance = CASE
                    WHEN (NEW.account_type IN ('ASSET', 'EXPENSE')) = (entry_type = 'DEBIT') THEN amount
                    ELSE -amount
                END
        )
    ) THEN
        RAISE EXCEPTION 'Account opening ledger balance change requires a matching entry' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_account_opening_ledger_change
    AFTER UPDATE OF balance ON ledger_account DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance)
    EXECUTE FUNCTION validate_account_opening_ledger_change();
