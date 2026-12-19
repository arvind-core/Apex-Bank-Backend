ALTER TABLE financial_transaction DROP CONSTRAINT chk_financial_transaction_type,
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT',
            'CREDIT_CARD_REWARD_EARN', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY',
            'CREDIT_CARD_CREDIT_SETTLEMENT', 'LOAN_DISBURSEMENT', 'LOAN_PAYMENT', 'ACCOUNT_BRANCH_RELOCATION',
            'BRANCH_FUNDING_APPROVAL', 'BRANCH_FUNDS_RETURN', 'BRANCH_DEPOSIT_CONSOLIDATION')),
    ADD CONSTRAINT chk_branch_decommission_financial_event
        CHECK (transaction_type NOT IN ('BRANCH_FUNDS_RETURN', 'BRANCH_DEPOSIT_CONSOLIDATION')
            OR (status = 'SUCCESS' AND payment_method IS NULL AND fee_amount = 0));

CREATE INDEX ix_account_live_branch_consolidation ON account (branch_id, id) WHERE status <> 'CLOSED';
CREATE INDEX ix_central_ledger_branch_funds_return ON financial_transaction (transaction_at DESC, id DESC)
    WHERE transaction_type = 'BRANCH_FUNDS_RETURN';

CREATE TABLE branch_decommission_settlement (
    operation_id UUID PRIMARY KEY REFERENCES branch_decommission (id),
    funds_event_id UUID UNIQUE REFERENCES financial_transaction (id),
    deposits_event_id UUID UNIQUE REFERENCES financial_transaction (id),
    funds NUMERIC(19,2) NOT NULL CHECK (funds >= 0 AND funds <> 'NaN'),
    deposits NUMERIC(19,2) NOT NULL CHECK (deposits >= 0 AND deposits <> 'NaN'),
    central_before NUMERIC(19,2) NOT NULL CHECK (central_before >= 0 AND central_before <> 'NaN'),
    central_after NUMERIC(19,2) NOT NULL CHECK (central_after = central_before + funds),
    destination_before NUMERIC(19,2) NOT NULL CHECK (destination_before >= 0 AND destination_before <> 'NaN'),
    destination_after NUMERIC(19,2) NOT NULL CHECK (destination_after = destination_before + deposits),
    loan_receivables NUMERIC(19,2) NOT NULL CHECK (loan_receivables >= 0 AND loan_receivables <> 'NaN'),
    account_count INTEGER NOT NULL CHECK (account_count BETWEEN 0 AND 200),
    settled_at TIMESTAMPTZ NOT NULL CHECK (isfinite(settled_at)),
    recording_transaction_id XID8 NOT NULL UNIQUE DEFAULT pg_current_xact_id(),
    CHECK ((funds = 0) = (funds_event_id IS NULL)),
    CHECK ((deposits = 0) = (deposits_event_id IS NULL))
);

CREATE TABLE branch_decommission_account (
    operation_id UUID NOT NULL REFERENCES branch_decommission_settlement (operation_id),
    account_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    balance NUMERIC(19,2) NOT NULL CHECK (balance >= 0 AND balance <> 'NaN'),
    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'SUSPENDED', 'CLOSURE_COOLING')),
    previous_routing_revision BIGINT NOT NULL CHECK (previous_routing_revision >= 0),
    PRIMARY KEY (operation_id, account_id),
    FOREIGN KEY (account_id, customer_id) REFERENCES account (id, customer_id)
);

CREATE TRIGGER immutable_branch_decommission_settlement BEFORE UPDATE OR DELETE ON branch_decommission_settlement
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_branch_decommission_settlement BEFORE TRUNCATE ON branch_decommission_settlement
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER immutable_branch_decommission_account BEFORE UPDATE OR DELETE ON branch_decommission_account
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_branch_decommission_account BEFORE TRUNCATE ON branch_decommission_account
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION guard_branch_decommission_account() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM branch_decommission_settlement s
        JOIN branch_decommission d ON d.id = s.operation_id
        JOIN account a ON a.id = NEW.account_id
        WHERE s.operation_id = NEW.operation_id AND s.recording_transaction_id = pg_current_xact_id()
            AND d.status = 'PROCESSING' AND a.branch_id = d.source_branch_id
            AND (a.customer_id, a.balance, a.status, a.branch_routing_revision)
                = (NEW.customer_id, NEW.balance, NEW.status, NEW.previous_routing_revision)
    ) THEN
        RAISE EXCEPTION 'Decommission manifest requires a live source account in the same settlement' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_branch_decommission_account BEFORE INSERT ON branch_decommission_account
    FOR EACH ROW EXECUTE FUNCTION guard_branch_decommission_account();

CREATE OR REPLACE FUNCTION guard_branch_movement_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND ((transaction_type IN ('BRANCH_INITIAL_FUNDING', 'BRANCH_FUNDING_APPROVAL', 'BRANCH_FUNDS_RETURN') AND NEW.position_type = 'BRANCH_FUNDS')
            OR transaction_type IN ('LOAN_DISBURSEMENT', 'LOAN_PAYMENT')
            OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE',
                'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT', 'ACCOUNT_BRANCH_RELOCATION', 'BRANCH_DEPOSIT_CONSOLIDATION')
                AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION apply_account_routing_revision() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    relocation account_branch_relocation%ROWTYPE;
BEGIN
    IF NEW.branch_routing_revision IS DISTINCT FROM OLD.branch_routing_revision THEN
        RAISE EXCEPTION 'Account routing revision is managed by relocation' USING ERRCODE = '23514';
    END IF;
    IF NEW.branch_id IS NOT DISTINCT FROM OLD.branch_id THEN
        RETURN NEW;
    END IF;
    IF OLD.status <> 'CLOSED'
        AND (NEW.balance, NEW.status, NEW.suspended_until, NEW.closure_cooling_ends_at, NEW.closed_at, NEW.updated_at)
            IS NOT DISTINCT FROM (OLD.balance, OLD.status, OLD.suspended_until, OLD.closure_cooling_ends_at,
                OLD.closed_at, OLD.updated_at)
        AND EXISTS (
            SELECT FROM branch_decommission_account a
            JOIN branch_decommission_settlement s USING (operation_id)
            JOIN branch_decommission d ON d.id = s.operation_id
            JOIN branch_financial_position src ON src.branch_id = d.source_branch_id
            JOIN branch_financial_position dst ON dst.branch_id = d.destination_branch_id
            JOIN branch target ON target.id = d.destination_branch_id
            WHERE a.account_id = OLD.id AND a.customer_id = OLD.customer_id AND a.balance = OLD.balance
                AND a.status = OLD.status AND a.previous_routing_revision = OLD.branch_routing_revision
                AND d.source_branch_id = OLD.branch_id AND d.destination_branch_id = NEW.branch_id
                AND s.recording_transaction_id = pg_current_xact_id() AND d.status = 'PROCESSING'
                AND src.customer_deposit_position = 0 AND dst.customer_deposit_position = s.destination_after
                AND target.status = 'ACTIVE'
        ) THEN
        NEW.branch_routing_revision := OLD.branch_routing_revision + 1;
        RETURN NEW;
    END IF;
    SELECT * INTO relocation FROM account_branch_relocation
    WHERE account_id = OLD.id AND recording_transaction_id = pg_current_xact_id()
        AND source_branch_id = OLD.branch_id AND destination_branch_id = NEW.branch_id AND amount = OLD.balance;
    IF NOT FOUND OR OLD.status <> 'ACTIVE'
        OR (NEW.balance, NEW.status, NEW.suspended_until, NEW.closure_cooling_ends_at, NEW.closed_at, NEW.updated_at)
        IS DISTINCT FROM (OLD.balance, OLD.status, OLD.suspended_until, OLD.closure_cooling_ends_at, OLD.closed_at, OLD.updated_at)
        OR NOT EXISTS (SELECT FROM branch WHERE id = NEW.branch_id AND status = 'ACTIVE')
        OR NOT EXISTS (SELECT FROM branch_financial_position WHERE branch_id = OLD.branch_id
            AND customer_deposit_position = relocation.source_after)
        OR NOT EXISTS (SELECT FROM branch_financial_position WHERE branch_id = NEW.branch_id
            AND customer_deposit_position = relocation.destination_after)
    THEN
        RAISE EXCEPTION 'Account branch change requires reconciled relocation evidence' USING ERRCODE = '23514';
    END IF;
    NEW.branch_routing_revision := OLD.branch_routing_revision + 1;
    RETURN NEW;
END;
$$;

CREATE FUNCTION reconcile_branch_decommission_settlement() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    d branch_decommission%ROWTYPE;
    src TEXT;
    dst TEXT;
BEGIN
    SELECT * INTO STRICT d FROM branch_decommission WHERE id = NEW.operation_id;
    src := d.source_branch_id::text;
    dst := d.destination_branch_id::text;
    IF NEW.recording_transaction_id <> pg_current_xact_id() OR d.status NOT IN ('PROCESSING', 'COMPLETED')
        OR NEW.settled_at < d.scheduled_at
        OR EXISTS (SELECT FROM account WHERE branch_id = d.source_branch_id AND status <> 'CLOSED')
        OR EXISTS (SELECT FROM branch_decommission_account m JOIN account a ON a.id = m.account_id
            WHERE m.operation_id = d.id AND (a.branch_id, a.balance, a.status, a.branch_routing_revision)
                IS DISTINCT FROM (d.destination_branch_id, m.balance, m.status, m.previous_routing_revision + 1))
        OR (SELECT count(*) FROM branch_decommission_account WHERE operation_id = d.id) <> NEW.account_count
        OR (SELECT coalesce(sum(balance), 0) FROM branch_decommission_account WHERE operation_id = d.id) <> NEW.deposits
        OR NOT EXISTS (SELECT FROM branch_financial_position
            WHERE branch_id = d.source_branch_id AND customer_deposit_position = 0)
        OR NOT EXISTS (SELECT FROM branch_financial_position
            WHERE branch_id = d.destination_branch_id AND customer_deposit_position = NEW.destination_after)
        OR EXISTS (SELECT FROM ledger_account WHERE branch_id = d.source_branch_id AND balance <> 0)
        OR NOT EXISTS (SELECT FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING' AND balance = NEW.central_after)
        OR NOT EXISTS (SELECT FROM ledger_account WHERE account_code = 'LOAN_RECEIVABLES' AND balance = NEW.loan_receivables)
        OR (NEW.destination_after > 0 AND (SELECT count(*) FROM ledger_account
            WHERE account_code IN ('CUSTOMER_DEPOSIT_BACKING:' || dst, 'CUSTOMER_DEPOSIT_LIABILITY:' || dst)
                AND balance = NEW.destination_after) <> 2)
    THEN
        RAISE EXCEPTION 'Branch decommission balances or account manifest do not reconcile' USING ERRCODE = '23514';
    END IF;

    IF EXISTS (
        WITH expected(id, type, amount) AS (
            SELECT NEW.funds_event_id, 'BRANCH_FUNDS_RETURN', NEW.funds WHERE NEW.funds > 0
            UNION ALL SELECT NEW.deposits_event_id, 'BRANCH_DEPOSIT_CONSOLIDATION', NEW.deposits WHERE NEW.deposits > 0
        ), actual AS (
            SELECT id, transaction_type, amount FROM financial_transaction
            WHERE id IN (NEW.funds_event_id, NEW.deposits_event_id) AND transaction_at = NEW.settled_at
                AND status = 'SUCCESS' AND recording_transaction_id = NEW.recording_transaction_id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR EXISTS (
        WITH expected(event, code, side, amount) AS (
            SELECT NEW.funds_event_id, code, side, NEW.funds
            FROM (VALUES ('CENTRAL_FUNDING', 'DEBIT'), ('BRANCH_FUNDS:' || src, 'CREDIT')) AS lines(code, side)
            WHERE NEW.funds > 0
            UNION ALL
            SELECT NEW.deposits_event_id, code, side, NEW.deposits FROM (VALUES
                ('CUSTOMER_DEPOSIT_LIABILITY:' || src, 'DEBIT'), ('CUSTOMER_DEPOSIT_BACKING:' || src, 'CREDIT'),
                ('CUSTOMER_DEPOSIT_BACKING:' || dst, 'DEBIT'), ('CUSTOMER_DEPOSIT_LIABILITY:' || dst, 'CREDIT')
            ) AS lines(code, side) WHERE NEW.deposits > 0
        ), actual AS (
            SELECT e.financial_transaction_id, a.account_code, e.entry_type, e.amount
            FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id IN (NEW.funds_event_id, NEW.deposits_event_id)
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR EXISTS (
        WITH expected(event, branch_id, position, previous, resulting) AS (
            SELECT NEW.funds_event_id, d.source_branch_id, 'BRANCH_FUNDS', NEW.funds, 0 WHERE NEW.funds > 0
            UNION ALL SELECT NEW.deposits_event_id, d.source_branch_id, 'CUSTOMER_DEPOSIT_POSITION', NEW.deposits, 0
                WHERE NEW.deposits > 0
            UNION ALL SELECT NEW.deposits_event_id, d.destination_branch_id, 'CUSTOMER_DEPOSIT_POSITION',
                NEW.destination_before, NEW.destination_after WHERE NEW.deposits > 0
        ), actual AS (
            SELECT financial_transaction_id, branch_id, position_type, previous_position, resulting_position
            FROM branch_financial_movement WHERE financial_transaction_id IN (NEW.funds_event_id, NEW.deposits_event_id)
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR EXISTS (
        WITH expected(event, type, reference, snapshot) AS (
            SELECT NEW.funds_event_id, 'CENTRAL_LEDGER', 'CENTRAL_FUNDING', account_name
                FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING' AND NEW.funds > 0
            UNION ALL SELECT NEW.funds_event_id, 'BRANCH', src, name
                FROM branch WHERE id = d.source_branch_id AND NEW.funds > 0
            UNION ALL SELECT NEW.deposits_event_id, 'BRANCH', id::text, name
                FROM branch WHERE id IN (d.source_branch_id, d.destination_branch_id) AND NEW.deposits > 0
        ), actual AS (
            SELECT financial_transaction_id, party_type, party_reference, display_snapshot
            FROM transaction_party WHERE financial_transaction_id IN (NEW.funds_event_id, NEW.deposits_event_id)
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR (NEW.funds > 0 AND NOT EXISTS (
        SELECT FROM central_ledger_movement WHERE financial_transaction_id = NEW.funds_event_id
            AND previous_balance = NEW.central_before AND resulting_balance = NEW.central_after
    )) OR EXISTS (SELECT FROM central_ledger_movement WHERE financial_transaction_id = NEW.deposits_event_id)
      OR EXISTS (SELECT FROM transaction_account_effect WHERE financial_transaction_id IN (NEW.funds_event_id, NEW.deposits_event_id))
    THEN
        RAISE EXCEPTION 'Branch decommission journal or position movements do not reconcile' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER reconcile_branch_decommission_settlement AFTER INSERT ON branch_decommission_settlement
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reconcile_branch_decommission_settlement();

CREATE FUNCTION require_branch_decommission_settlement() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM branch_decommission_settlement
        WHERE NEW.id IN (funds_event_id, deposits_event_id) AND recording_transaction_id = NEW.recording_transaction_id) THEN
        RAISE EXCEPTION 'Branch decommission event requires its same-transaction settlement' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER require_branch_decommission_settlement AFTER INSERT ON financial_transaction
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.transaction_type IN ('BRANCH_FUNDS_RETURN', 'BRANCH_DEPOSIT_CONSOLIDATION'))
    EXECUTE FUNCTION require_branch_decommission_settlement();

CREATE FUNCTION reconcile_branch_decommission_ledger_delta() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    delta NUMERIC;
BEGIN
    IF NOT EXISTS (SELECT FROM branch_decommission_settlement WHERE recording_transaction_id = pg_current_xact_id()) THEN
        RETURN NEW;
    END IF;
    SELECT coalesce(sum(CASE WHEN (NEW.account_type = 'ASSET') = (e.entry_type = 'DEBIT')
            THEN e.amount ELSE -e.amount END), 0) INTO delta
    FROM ledger_entry e JOIN financial_transaction f ON f.id = e.financial_transaction_id
    WHERE f.recording_transaction_id = pg_current_xact_id() AND e.ledger_account_id = NEW.id
        AND f.transaction_type IN ('BRANCH_FUNDS_RETURN', 'BRANCH_DEPOSIT_CONSOLIDATION');
    IF OLD.balance_change_transaction_id = pg_current_xact_id() OR NEW.balance - OLD.balance IS DISTINCT FROM delta THEN
        RAISE EXCEPTION 'Branch decommission ledger delta does not match the journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER reconcile_branch_decommission_ledger_delta AFTER UPDATE OF balance ON ledger_account
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance)
    EXECUTE FUNCTION reconcile_branch_decommission_ledger_delta();
