ALTER TABLE financial_transaction DROP CONSTRAINT chk_financial_transaction_type,
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT',
            'CREDIT_CARD_REWARD_EARN', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY',
            'CREDIT_CARD_CREDIT_SETTLEMENT', 'LOAN_DISBURSEMENT', 'LOAN_PAYMENT', 'ACCOUNT_BRANCH_RELOCATION')),
    ADD CONSTRAINT chk_account_relocation_event CHECK (transaction_type <> 'ACCOUNT_BRANCH_RELOCATION'
        OR (status = 'SUCCESS' AND payment_method IS NULL AND fee_amount = 0));

ALTER TABLE account ADD COLUMN branch_routing_revision BIGINT NOT NULL DEFAULT 0 CHECK (branch_routing_revision >= 0);

CREATE TABLE account_branch_relocation (
    id UUID PRIMARY KEY,
    request_id UUID UNIQUE REFERENCES branch_transfer_request (id),
    financial_transaction_id UUID UNIQUE REFERENCES financial_transaction (id),
    account_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    source_branch_id UUID NOT NULL REFERENCES branch (id),
    destination_branch_id UUID NOT NULL REFERENCES branch (id),
    moved_at TIMESTAMPTZ NOT NULL CHECK (isfinite(moved_at)),
    amount NUMERIC(19,2) NOT NULL CHECK (amount >= 0 AND amount <> 'NaN'::numeric),
    source_before NUMERIC(19,2) NOT NULL CHECK (source_before >= 0 AND source_before <> 'NaN'::numeric),
    source_after NUMERIC(19,2) NOT NULL CHECK (source_after >= 0 AND source_after <> 'NaN'::numeric),
    destination_before NUMERIC(19,2) NOT NULL CHECK (destination_before >= 0 AND destination_before <> 'NaN'::numeric),
    destination_after NUMERIC(19,2) NOT NULL CHECK (destination_after >= 0 AND destination_after <> 'NaN'::numeric),
    recording_transaction_id XID8 NOT NULL DEFAULT pg_current_xact_id(),
    FOREIGN KEY (account_id, customer_id) REFERENCES account (id, customer_id),
    UNIQUE (account_id, recording_transaction_id),
    CHECK (source_branch_id <> destination_branch_id),
    CHECK ((amount = 0) = (financial_transaction_id IS NULL)),
    CHECK (source_after = source_before - amount AND destination_after = destination_before + amount)
);
CREATE INDEX ix_account_branch_relocation_history ON account_branch_relocation (account_id, moved_at, id);
CREATE INDEX ix_account_branch_relocation_recording ON account_branch_relocation (recording_transaction_id);

CREATE FUNCTION guard_relocation_evidence() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.recording_transaction_id IS DISTINCT FROM pg_current_xact_id()
        OR NOT EXISTS (SELECT FROM account WHERE id = NEW.account_id AND customer_id = NEW.customer_id
            AND branch_id = NEW.source_branch_id AND status = 'ACTIVE' AND balance = NEW.amount)
        OR NOT EXISTS (SELECT FROM branch_financial_position WHERE branch_id = NEW.source_branch_id
            AND customer_deposit_position = NEW.source_before)
        OR NOT EXISTS (SELECT FROM branch_financial_position WHERE branch_id = NEW.destination_branch_id
            AND customer_deposit_position = NEW.destination_before)
        OR (NEW.request_id IS NOT NULL AND NOT EXISTS (SELECT FROM branch_transfer_request r
            WHERE r.id = NEW.request_id AND (r.account_id, r.customer_id, r.source_branch_id, r.destination_branch_id)
                = (NEW.account_id, NEW.customer_id, NEW.source_branch_id, NEW.destination_branch_id)
            AND r.status IN ('SCHEDULED', 'PROCESSING')))
        OR (NEW.financial_transaction_id IS NOT NULL AND NOT EXISTS (
            SELECT FROM financial_transaction f WHERE f.id = NEW.financial_transaction_id
            AND f.recording_transaction_id = NEW.recording_transaction_id
            AND f.transaction_type = 'ACCOUNT_BRANCH_RELOCATION' AND f.amount = NEW.amount AND f.transaction_at = NEW.moved_at))
    THEN
        RAISE EXCEPTION 'Relocation evidence must match the current account and deposit positions' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_relocation_evidence BEFORE INSERT ON account_branch_relocation
    FOR EACH ROW EXECUTE FUNCTION guard_relocation_evidence();
CREATE TRIGGER immutable_relocation_evidence BEFORE UPDATE OR DELETE ON account_branch_relocation
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_relocation_evidence BEFORE TRUNCATE ON account_branch_relocation
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE OR REPLACE FUNCTION guard_branch_movement_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND ((transaction_type = 'BRANCH_INITIAL_FUNDING' AND NEW.position_type = 'BRANCH_FUNDS')
            OR transaction_type IN ('LOAN_DISBURSEMENT', 'LOAN_PAYMENT')
            OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE',
                'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT', 'ACCOUNT_BRANCH_RELOCATION')
                AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION apply_account_routing_revision() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    relocation account_branch_relocation%ROWTYPE;
BEGIN
    IF NEW.branch_routing_revision IS DISTINCT FROM OLD.branch_routing_revision THEN
        RAISE EXCEPTION 'Account routing revision is managed by relocation' USING ERRCODE = '23514';
    END IF;
    IF NEW.branch_id IS NOT DISTINCT FROM OLD.branch_id THEN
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

CREATE TRIGGER apply_account_routing_revision BEFORE UPDATE OF branch_id, branch_routing_revision ON account
    FOR EACH ROW EXECUTE FUNCTION apply_account_routing_revision();

CREATE FUNCTION reconcile_account_relocation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM account WHERE id = NEW.account_id AND branch_id = NEW.destination_branch_id) THEN
        RAISE EXCEPTION 'Relocation evidence has no account branch change' USING ERRCODE = '23514';
    END IF;
    IF NEW.amount = 0 THEN
        RETURN NEW;
    END IF;
    IF EXISTS (
        WITH expected(branch_id, previous_position, resulting_position) AS (
            VALUES (NEW.source_branch_id, NEW.source_before, NEW.source_after),
                (NEW.destination_branch_id, NEW.destination_before, NEW.destination_after)
        ), actual AS (
            SELECT branch_id, previous_position, resulting_position FROM branch_financial_movement
            WHERE financial_transaction_id = NEW.financial_transaction_id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR EXISTS (
        WITH expected(code, side, amount) AS (
            VALUES ('CUSTOMER_DEPOSIT_LIABILITY:' || NEW.source_branch_id, 'DEBIT', NEW.amount),
                ('CUSTOMER_DEPOSIT_BACKING:' || NEW.source_branch_id, 'CREDIT', NEW.amount),
                ('CUSTOMER_DEPOSIT_BACKING:' || NEW.destination_branch_id, 'DEBIT', NEW.amount),
                ('CUSTOMER_DEPOSIT_LIABILITY:' || NEW.destination_branch_id, 'CREDIT', NEW.amount)
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id = NEW.financial_transaction_id AND a.status = 'ACTIVE'
                AND a.balance_change_transaction_id = NEW.recording_transaction_id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR (SELECT count(*) FROM ledger_entry WHERE financial_transaction_id = NEW.financial_transaction_id) <> 4
    OR EXISTS (
        WITH expected(kind, reference, label) AS (
            SELECT 'ACCOUNT', a.id::text, a.account_number FROM account a WHERE id = NEW.account_id
            UNION ALL SELECT 'BRANCH', b.id::text, b.name FROM branch b WHERE b.id IN (NEW.source_branch_id, NEW.destination_branch_id)
        ), actual AS (
            SELECT party_type, party_reference, display_snapshot FROM transaction_party
            WHERE financial_transaction_id = NEW.financial_transaction_id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR EXISTS (SELECT FROM transaction_account_effect WHERE financial_transaction_id = NEW.financial_transaction_id)
    OR EXISTS (SELECT FROM central_ledger_movement WHERE financial_transaction_id = NEW.financial_transaction_id)
    THEN
        RAISE EXCEPTION 'Relocation journal, parties and branch movements do not reconcile' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER reconcile_account_relocation AFTER INSERT ON account_branch_relocation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION reconcile_account_relocation();

CREATE FUNCTION require_relocation_event_evidence() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM account_branch_relocation WHERE financial_transaction_id = NEW.id
            AND recording_transaction_id = NEW.recording_transaction_id) THEN
        RAISE EXCEPTION 'Relocation financial event requires relocation evidence' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER require_relocation_event_evidence AFTER INSERT ON financial_transaction
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.transaction_type = 'ACCOUNT_BRANCH_RELOCATION')
    EXECUTE FUNCTION require_relocation_event_evidence();

CREATE FUNCTION reconcile_relocation_ledger_delta() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    posted NUMERIC;
BEGIN
    IF NOT EXISTS (SELECT FROM account_branch_relocation WHERE recording_transaction_id = pg_current_xact_id())
        OR OLD.balance_change_transaction_id = pg_current_xact_id() THEN
        RETURN NEW;
    END IF;
    SELECT coalesce(sum(CASE WHEN (NEW.account_type = 'ASSET') = (e.entry_type = 'DEBIT')
                THEN e.amount ELSE -e.amount END), 0)
    INTO posted
    FROM ledger_entry e JOIN financial_transaction f ON f.id = e.financial_transaction_id
    WHERE e.ledger_account_id = NEW.id AND f.recording_transaction_id = pg_current_xact_id()
        AND f.transaction_type = 'ACCOUNT_BRANCH_RELOCATION';
    IF (SELECT balance FROM ledger_account WHERE id = NEW.id) - OLD.balance IS DISTINCT FROM posted THEN
        RAISE EXCEPTION 'Ledger changes must reconcile to relocation entries' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER reconcile_relocation_ledger_delta AFTER UPDATE OF balance ON ledger_account
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance)
    EXECUTE FUNCTION reconcile_relocation_ledger_delta();
