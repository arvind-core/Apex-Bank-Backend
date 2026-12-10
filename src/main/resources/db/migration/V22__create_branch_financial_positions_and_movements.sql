ALTER TABLE ledger_account
    ADD COLUMN branch_id UUID REFERENCES branch (id),
    ADD CONSTRAINT uk_ledger_account_branch UNIQUE (branch_id),
    ADD CONSTRAINT uk_ledger_account_id_branch UNIQUE (id, branch_id),
    ADD CONSTRAINT chk_ledger_branch_funding_account CHECK (
        (branch_id IS NULL AND account_code NOT LIKE 'BRANCH_FUNDS:%')
        OR (branch_id IS NOT NULL AND account_code = 'BRANCH_FUNDS:' || branch_id::TEXT
            AND account_type = 'ASSET' AND balance >= 0)
    );

CREATE FUNCTION guard_ledger_branch_ownership() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.branch_id IS DISTINCT FROM OLD.branch_id THEN
        RAISE EXCEPTION 'Ledger account branch ownership is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER immutable_ledger_branch_ownership BEFORE UPDATE ON ledger_account
    FOR EACH ROW EXECUTE FUNCTION guard_ledger_branch_ownership();

CREATE TABLE branch_financial_position (
    branch_id UUID PRIMARY KEY REFERENCES branch (id),
    funding_account_id UUID NOT NULL,
    customer_deposit_position NUMERIC(19,2) NOT NULL CHECK (
        customer_deposit_position >= 0 AND customer_deposit_position <> 'NaN'::NUMERIC
    ),
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    updated_at TIMESTAMPTZ NOT NULL CHECK (isfinite(updated_at) AND updated_at >= created_at),
    CONSTRAINT uk_branch_position_funding_account UNIQUE (funding_account_id),
    CONSTRAINT fk_branch_position_funding_account
        FOREIGN KEY (funding_account_id, branch_id) REFERENCES ledger_account (id, branch_id)
);

ALTER TABLE branch ADD CONSTRAINT fk_branch_financial_position
    FOREIGN KEY (id) REFERENCES branch_financial_position (branch_id)
    DEFERRABLE INITIALLY DEFERRED;

CREATE FUNCTION guard_branch_opening_balance() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'ledger_account' THEN
        IF NEW.branch_id IS NOT NULL AND NEW.balance <> 0 THEN
            RAISE EXCEPTION 'A branch funding account must open at zero' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.customer_deposit_position <> 0 THEN
        RAISE EXCEPTION 'A branch customer deposit position must open at zero' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER zero_opening_branch_funds BEFORE INSERT ON ledger_account
    FOR EACH ROW EXECUTE FUNCTION guard_branch_opening_balance();
CREATE TRIGGER zero_opening_branch_deposits BEFORE INSERT ON branch_financial_position
    FOR EACH ROW EXECUTE FUNCTION guard_branch_opening_balance();

CREATE TABLE branch_financial_movement (
    id UUID PRIMARY KEY,
    financial_transaction_id UUID NOT NULL REFERENCES financial_transaction (id),
    branch_id UUID NOT NULL REFERENCES branch_financial_position (branch_id),
    position_type VARCHAR(32) NOT NULL CHECK (position_type IN ('BRANCH_FUNDS', 'CUSTOMER_DEPOSIT_POSITION')),
    direction VARCHAR(16) NOT NULL CHECK (direction IN ('INCREASE', 'DECREASE')),
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0 AND amount <> 'NaN'::NUMERIC),
    previous_position NUMERIC(19,2) NOT NULL CHECK (previous_position >= 0 AND previous_position <> 'NaN'::NUMERIC),
    resulting_position NUMERIC(19,2) NOT NULL CHECK (resulting_position >= 0 AND resulting_position <> 'NaN'::NUMERIC),
    CONSTRAINT chk_branch_movement_delta CHECK (
        resulting_position - previous_position = CASE WHEN direction = 'INCREASE' THEN amount ELSE -amount END
    ),
    CONSTRAINT uk_branch_movement_event_position UNIQUE (financial_transaction_id, branch_id, position_type)
);

CREATE INDEX idx_branch_financial_movement_branch ON branch_financial_movement (branch_id);

CREATE FUNCTION guard_branch_movement_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction
        WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
            AND transaction_type <> 'CENTRAL_FUND_INJECTION'
    ) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_branch_movement_recording BEFORE INSERT ON branch_financial_movement
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER validate_branch_movement_event BEFORE INSERT ON branch_financial_movement
    FOR EACH ROW EXECUTE FUNCTION guard_branch_movement_event();
CREATE TRIGGER immutable_branch_financial_movement BEFORE UPDATE OR DELETE ON branch_financial_movement
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_branch_financial_movement BEFORE TRUNCATE ON branch_financial_movement
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
