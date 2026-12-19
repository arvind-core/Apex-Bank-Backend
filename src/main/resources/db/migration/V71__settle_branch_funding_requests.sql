ALTER TABLE financial_transaction DROP CONSTRAINT chk_financial_transaction_type,
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT',
            'CREDIT_CARD_REWARD_EARN', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY',
            'CREDIT_CARD_CREDIT_SETTLEMENT', 'LOAN_DISBURSEMENT', 'LOAN_PAYMENT', 'ACCOUNT_BRANCH_RELOCATION',
            'BRANCH_FUNDING_APPROVAL')),
    ADD CONSTRAINT chk_branch_funding_event CHECK (transaction_type <> 'BRANCH_FUNDING_APPROVAL'
        OR (payment_method IS NULL AND fee_amount = 0
            AND (status = 'SUCCESS' OR failure_reason = 'INSUFFICIENT_CENTRAL_LEDGER_FUNDS')));

CREATE UNIQUE INDEX uk_branch_funding_posting_transaction ON financial_transaction (recording_transaction_id)
    WHERE transaction_type = 'BRANCH_FUNDING_APPROVAL';
CREATE INDEX ix_central_ledger_branch_funding_history ON financial_transaction (transaction_at DESC, id DESC)
    WHERE status = 'SUCCESS' AND transaction_type = 'BRANCH_FUNDING_APPROVAL';

CREATE TABLE branch_funding_attempt (
    financial_transaction_id UUID PRIMARY KEY REFERENCES financial_transaction (id),
    request_id UUID NOT NULL REFERENCES branch_funding_request (id),
    admin_id UUID NOT NULL,
    admin_role VARCHAR(32) GENERATED ALWAYS AS ('ADMIN'::VARCHAR(32)) STORED,
    policy_version BIGINT NOT NULL REFERENCES configuration_history (version),
    key_digest VARCHAR(64) NOT NULL CHECK (key_digest ~ '^[0-9a-f]{64}$'),
    UNIQUE (admin_id, key_digest),
    FOREIGN KEY (admin_id, admin_role) REFERENCES user_account (id, role)
);
CREATE INDEX ix_branch_funding_attempt_request ON branch_funding_attempt (request_id);

CREATE FUNCTION guard_branch_funding_attempt() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT FROM financial_transaction f
        JOIN branch_funding_request r ON r.id = NEW.request_id
        JOIN branch b ON b.id = r.branch_id
        JOIN configuration_history h ON h.version = NEW.policy_version
        WHERE f.id = NEW.financial_transaction_id AND f.transaction_type = 'BRANCH_FUNDING_APPROVAL'
          AND f.recording_transaction_id = pg_current_xact_id() AND f.transaction_at >= r.created_at
          AND r.status = 'PENDING' AND b.status = 'ACTIVE' AND h.setting_key = 'branchFundingPolicy'
          AND f.amount BETWEEN (h.value->>'minimum')::numeric AND (h.value->>'maximum')::numeric
        FOR SHARE OF b
    ) THEN
        RAISE EXCEPTION 'A funding attempt requires a current pending request and its same-transaction event'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_branch_funding_attempt_insert BEFORE INSERT ON branch_funding_attempt
    FOR EACH ROW EXECUTE FUNCTION guard_branch_funding_attempt();
CREATE TRIGGER immutable_branch_funding_attempt BEFORE UPDATE OR DELETE ON branch_funding_attempt
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_branch_funding_attempt BEFORE TRUNCATE ON branch_funding_attempt
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE OR REPLACE FUNCTION guard_branch_funding_request() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR NOT EXISTS (
            SELECT 1 FROM branch b JOIN branch_manager_assignment a ON a.branch_id = b.id
            WHERE b.id = NEW.branch_id AND b.status = 'ACTIVE' AND b.current_manager_id = NEW.manager_id
              AND a.id = NEW.assignment_id AND a.status = 'ACTIVE' AND a.assigned_at <= NEW.created_at
            FOR SHARE OF b
        ) OR NOT EXISTS (
            SELECT 1 FROM configuration_history h
            WHERE h.version = NEW.request_policy_version AND h.setting_key = 'branchFundingPolicy'
              AND NEW.requested_amount BETWEEN (h.value->>'minimum')::numeric AND (h.value->>'maximum')::numeric
        ) THEN
            RAISE EXCEPTION 'A pending funding request requires an active assignment and valid policy'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF TG_OP <> 'UPDATE' THEN
        RAISE EXCEPTION 'Branch funding request history is permanent' USING ERRCODE = '23514';
    END IF;

    IF OLD.status <> 'PENDING' OR NEW.status NOT IN ('APPROVED', 'REJECTED')
        OR (NEW.id, NEW.branch_id, NEW.manager_id, NEW.assignment_id, NEW.create_key_digest,
            NEW.request_policy_version, NEW.requested_amount, NEW.reason, NEW.created_at)
        IS DISTINCT FROM (OLD.id, OLD.branch_id, OLD.manager_id, OLD.assignment_id, OLD.create_key_digest,
                          OLD.request_policy_version, OLD.requested_amount, OLD.reason, OLD.created_at)
        OR NOT EXISTS (SELECT FROM branch WHERE id = OLD.branch_id AND status = 'ACTIVE' FOR SHARE)
    THEN
        RAISE EXCEPTION 'Branch funding history permits one decision at an active branch' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'APPROVED' AND NOT EXISTS (
        SELECT FROM branch_funding_attempt a JOIN financial_transaction f ON f.id = a.financial_transaction_id
        WHERE f.id = NEW.event_id AND f.recording_transaction_id = pg_current_xact_id()
          AND f.status = 'SUCCESS' AND f.amount = NEW.approved_amount AND f.transaction_at = NEW.decided_at
          AND a.request_id = NEW.id AND a.admin_id = NEW.decided_by AND a.policy_version = NEW.decision_policy_version
    ) THEN
        RAISE EXCEPTION 'Approved funding must match the same-transaction funding attempt' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_branch_movement_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND ((transaction_type IN ('BRANCH_INITIAL_FUNDING', 'BRANCH_FUNDING_APPROVAL') AND NEW.position_type = 'BRANCH_FUNDS')
            OR transaction_type IN ('LOAN_DISBURSEMENT', 'LOAN_PAYMENT')
            OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE',
                'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT', 'ACCOUNT_BRANCH_RELOCATION')
                AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION validate_branch_funding_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    request branch_funding_request%ROWTYPE;
    central ledger_account%ROWTYPE;
    funding ledger_account%ROWTYPE;
BEGIN
    SELECT r.* INTO request FROM branch_funding_attempt a JOIN branch_funding_request r ON r.id = a.request_id
        WHERE a.financial_transaction_id = NEW.id;
    SELECT * INTO central FROM ledger_account WHERE account_code = 'CENTRAL_FUNDING'
        AND account_type = 'ASSET' AND status = 'ACTIVE';
    SELECT l.* INTO funding FROM branch_financial_position p JOIN ledger_account l ON l.id = p.funding_account_id
        WHERE p.branch_id = request.branch_id AND l.branch_id = request.branch_id AND l.account_type = 'ASSET'
          AND l.status = 'ACTIVE' AND l.account_code = 'BRANCH_FUNDS:' || request.branch_id::text;
    IF request.id IS NULL OR central.id IS NULL OR funding.id IS NULL
        OR (SELECT count(*) FROM transaction_party WHERE financial_transaction_id = NEW.id) <> 2
        OR NOT EXISTS (SELECT FROM transaction_party WHERE financial_transaction_id = NEW.id
            AND party_type = 'BRANCH' AND party_reference = request.branch_id::text)
        OR NOT EXISTS (SELECT FROM transaction_party WHERE financial_transaction_id = NEW.id
            AND party_type = 'CENTRAL_LEDGER' AND party_reference = 'CENTRAL_FUNDING') THEN
        RAISE EXCEPTION 'Missing funding request, positions or parties' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'FAILED' THEN
        IF request.status <> 'PENDING' OR central.balance >= NEW.amount
            OR EXISTS (SELECT FROM central_ledger_movement WHERE financial_transaction_id = NEW.id)
            OR EXISTS (SELECT FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) THEN
            RAISE EXCEPTION 'A shortfall may only record an unchanged pending request without movement'
                USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF request.status <> 'APPROVED' OR request.event_id IS DISTINCT FROM NEW.id
        OR central.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR funding.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR (SELECT count(*) FROM ledger_entry WHERE financial_transaction_id = NEW.id) <> 2
        OR NOT EXISTS (SELECT FROM ledger_entry WHERE financial_transaction_id = NEW.id
            AND ledger_account_id = central.id AND entry_type = 'CREDIT' AND amount = NEW.amount)
        OR NOT EXISTS (SELECT FROM ledger_entry WHERE financial_transaction_id = NEW.id
            AND ledger_account_id = funding.id AND entry_type = 'DEBIT' AND amount = NEW.amount)
        OR NOT EXISTS (SELECT FROM central_ledger_movement WHERE financial_transaction_id = NEW.id
            AND previous_balance - resulting_balance = NEW.amount AND resulting_balance = central.balance)
        OR NOT EXISTS (SELECT FROM branch_financial_movement WHERE financial_transaction_id = NEW.id
            AND branch_id = request.branch_id AND position_type = 'BRANCH_FUNDS' AND direction = 'INCREASE'
            AND amount = NEW.amount AND resulting_position = funding.balance)
        OR (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 1 THEN
        RAISE EXCEPTION 'Approved funding must reconcile both balances, movements and entries' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_branch_funding_approval_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.transaction_type = 'BRANCH_FUNDING_APPROVAL')
    EXECUTE FUNCTION validate_branch_funding_event();

CREATE FUNCTION validate_branch_funding_ledger_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    event UUID;
    net NUMERIC;
BEGIN
    SELECT id INTO event FROM financial_transaction
      WHERE transaction_type = 'BRANCH_FUNDING_APPROVAL' AND recording_transaction_id = pg_current_xact_id();
    IF event IS NOT NULL THEN
        SELECT sum(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END) INTO net
          FROM ledger_entry WHERE financial_transaction_id = event AND ledger_account_id = NEW.id;
        IF OLD.balance_change_transaction_id = pg_current_xact_id() OR NEW.balance - OLD.balance IS DISTINCT FROM net THEN
            RAISE EXCEPTION 'Branch funding balance changes require their exact journal entries' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_branch_funding_ledger_change
    AFTER UPDATE OF balance ON ledger_account DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance) EXECUTE FUNCTION validate_branch_funding_ledger_change();
