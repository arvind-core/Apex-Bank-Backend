ALTER TABLE bank_configuration
    ADD COLUMN transfer_minimum NUMERIC,
    ADD COLUMN transfer_maximum NUMERIC,
    ADD COLUMN account_ifsc_maximum NUMERIC,
    ADD COLUMN own_account_maximum NUMERIC,
    ADD COLUMN upi_maximum NUMERIC,
    ADD COLUMN transfer_daily_maximum NUMERIC,
    ADD COLUMN transfer_daily_count INTEGER CHECK (transfer_daily_count > 0),
    ADD COLUMN transfer_otp_threshold NUMERIC,
    ADD COLUMN account_ifsc_fee NUMERIC NOT NULL DEFAULT 0,
    ADD COLUMN own_account_fee NUMERIC NOT NULL DEFAULT 0,
    ADD COLUMN upi_fee NUMERIC NOT NULL DEFAULT 0;

ALTER TABLE bank_configuration ADD CONSTRAINT chk_transfer_amounts CHECK (
    transfer_minimum BETWEEN .01 AND 99999999999999999.99 AND transfer_minimum = trunc(transfer_minimum, 2)
    AND transfer_maximum BETWEEN .01 AND 99999999999999999.99 AND transfer_maximum = trunc(transfer_maximum, 2)
    AND account_ifsc_maximum BETWEEN .01 AND 99999999999999999.99 AND account_ifsc_maximum = trunc(account_ifsc_maximum, 2)
    AND own_account_maximum BETWEEN .01 AND 99999999999999999.99 AND own_account_maximum = trunc(own_account_maximum, 2)
    AND upi_maximum BETWEEN .01 AND 99999999999999999.99 AND upi_maximum = trunc(upi_maximum, 2)
    AND transfer_daily_maximum BETWEEN .01 AND 99999999999999999.99 AND transfer_daily_maximum = trunc(transfer_daily_maximum, 2)
    AND transfer_otp_threshold BETWEEN 0 AND 99999999999999999.99
    AND transfer_otp_threshold = trunc(transfer_otp_threshold, 2)
    AND transfer_minimum <= transfer_maximum AND transfer_minimum <= transfer_daily_maximum
    AND account_ifsc_fee BETWEEN 0 AND 99999999999999999.99 AND account_ifsc_fee = trunc(account_ifsc_fee, 2)
    AND own_account_fee BETWEEN 0 AND 99999999999999999.99 AND own_account_fee = trunc(own_account_fee, 2)
    AND upi_fee BETWEEN 0 AND 99999999999999999.99 AND upi_fee = trunc(upi_fee, 2)
);

ALTER TABLE financial_transaction
    DROP CONSTRAINT chk_financial_transaction_type,
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER')
    ),
    ADD COLUMN fee_amount NUMERIC NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_transfer_fee_amount CHECK (
        fee_amount BETWEEN 0 AND 99999999999999999.99 AND fee_amount = trunc(fee_amount, 2)
        AND (transaction_type = 'ACCOUNT_TRANSFER' AND status = 'SUCCESS' OR fee_amount = 0)
    ),
    ADD CONSTRAINT chk_transfer_payment_method CHECK (
        transaction_type <> 'ACCOUNT_TRANSFER'
        OR (payment_method IS NOT NULL AND payment_method IN ('ACCOUNT_IFSC', 'OWN_ACCOUNT', 'UPI'))
    );

ALTER TABLE ledger_account ADD CONSTRAINT chk_transfer_fee_accounts CHECK (
    (account_code <> 'TRANSFER_FEE_BACKING' OR (account_type = 'ASSET' AND branch_id IS NULL AND balance >= 0))
    AND (account_code <> 'FEE_INCOME' OR (account_type = 'INCOME' AND branch_id IS NULL AND balance >= 0))
);

INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at)
VALUES
    ('00000000-0000-4000-8000-000000000004', 'TRANSFER_FEE_BACKING', 'Transfer Fee Backing',
        'ASSET', 'ACTIVE', 0, statement_timestamp(), statement_timestamp()),
    ('00000000-0000-4000-8000-000000000005', 'FEE_INCOME', 'Fee Income',
        'INCOME', 'ACTIVE', 0, statement_timestamp(), statement_timestamp());

CREATE UNIQUE INDEX uk_transfer_per_recording_transaction
    ON financial_transaction (recording_transaction_id) WHERE transaction_type = 'ACCOUNT_TRANSFER';

ALTER TABLE transaction_party
    ADD COLUMN account_id UUID,
    ADD COLUMN customer_id UUID,
    ADD CONSTRAINT fk_transfer_party_account_owner FOREIGN KEY (account_id, customer_id) REFERENCES account (id, customer_id),
    ADD COLUMN transfer_role VARCHAR(16),
    ADD CONSTRAINT chk_transfer_party CHECK (
        (account_id IS NULL AND customer_id IS NULL AND transfer_role IS NULL)
        OR (account_id IS NOT NULL AND customer_id IS NOT NULL AND transfer_role IS NOT NULL AND transfer_role IN ('SOURCE', 'DESTINATION')
            AND party_type = 'ACCOUNT' AND party_reference = account_id::TEXT)
    );

CREATE UNIQUE INDEX uk_transaction_transfer_role
    ON transaction_party (financial_transaction_id, transfer_role) WHERE transfer_role IS NOT NULL;
CREATE INDEX idx_transaction_transfer_party_account ON transaction_party (customer_id, financial_transaction_id)
    WHERE transfer_role = 'SOURCE';

CREATE OR REPLACE FUNCTION guard_transaction_account_effect_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
            AND transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER')
    ) THEN
        RAISE EXCEPTION 'Financial event cannot change a customer account balance' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_branch_movement_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
            AND ((transaction_type = 'BRANCH_INITIAL_FUNDING' AND NEW.position_type = 'BRANCH_FUNDS')
                OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER')
                    AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))
    ) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

ALTER TABLE account ADD COLUMN balance_change_transaction_id XID8;
ALTER TABLE branch_financial_position ADD COLUMN deposit_change_transaction_id XID8;

CREATE FUNCTION mark_transfer_balance_write() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_TABLE_NAME = 'account' THEN
        NEW.balance_change_transaction_id := CASE WHEN NEW.balance IS DISTINCT FROM OLD.balance
            THEN pg_current_xact_id() ELSE OLD.balance_change_transaction_id END;
    ELSE
        NEW.deposit_change_transaction_id := CASE WHEN NEW.customer_deposit_position IS DISTINCT FROM OLD.customer_deposit_position
            THEN pg_current_xact_id() ELSE OLD.deposit_change_transaction_id END;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER mark_account_balance_write BEFORE UPDATE ON account
    FOR EACH ROW EXECUTE FUNCTION mark_transfer_balance_write();
CREATE TRIGGER mark_branch_deposit_write BEFORE UPDATE ON branch_financial_position
    FOR EACH ROW EXECUTE FUNCTION mark_transfer_balance_write();

CREATE FUNCTION validate_transfer_ledger_delta() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    transfer_id UUID;
    net NUMERIC;
BEGIN
    SELECT id INTO transfer_id FROM financial_transaction
        WHERE transaction_type = 'ACCOUNT_TRANSFER' AND recording_transaction_id = pg_current_xact_id();
    IF transfer_id IS NOT NULL THEN
        SELECT coalesce(sum(CASE WHEN (NEW.account_type IN ('ASSET', 'EXPENSE')) = (entry_type = 'DEBIT')
                    THEN amount ELSE -amount END), 0)
        INTO net FROM ledger_entry WHERE financial_transaction_id = transfer_id AND ledger_account_id = NEW.id;
        IF OLD.balance_change_transaction_id = pg_current_xact_id()
            OR NEW.balance - OLD.balance <> net THEN
            RAISE EXCEPTION 'Transfer ledger balance change requires matching entries' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_transfer_ledger_change
    AFTER UPDATE OF balance ON ledger_account DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance) EXECUTE FUNCTION validate_transfer_ledger_delta();

CREATE FUNCTION validate_account_transfer() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    source account%ROWTYPE;
    destination account%ROWTYPE;
    cross_branch BOOLEAN;
    charges_fee BOOLEAN := NEW.fee_amount > 0;
    source_deposit_decrease NUMERIC;
    debit_total NUMERIC := NEW.amount + NEW.fee_amount;
    source_liability TEXT;
    source_backing TEXT;
    destination_liability TEXT;
    destination_backing TEXT;
BEGIN
    SELECT a.* INTO source FROM transaction_party p JOIN account a ON a.id = p.account_id
        WHERE p.financial_transaction_id = NEW.id AND p.transfer_role = 'SOURCE'
            AND p.display_snapshot = a.account_number;
    SELECT a.* INTO destination FROM transaction_party p JOIN account a ON a.id = p.account_id
        WHERE p.financial_transaction_id = NEW.id AND p.transfer_role = 'DESTINATION'
            AND p.display_snapshot = a.account_number;
    IF source.id IS NULL OR destination.id IS NULL OR source.id = destination.id
        OR source.status <> 'ACTIVE' OR destination.status <> 'ACTIVE'
        OR (NEW.payment_method = 'OWN_ACCOUNT' AND source.customer_id <> destination.customer_id)
        OR (SELECT count(*) FROM transaction_party WHERE financial_transaction_id = NEW.id) <> 2
        OR EXISTS (SELECT 1 FROM central_ledger_movement WHERE financial_transaction_id = NEW.id) THEN
        RAISE EXCEPTION 'Invalid transfer parties or Central Ledger movement' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'FAILED' THEN
        IF NEW.failure_reason <> 'INSUFFICIENT_FUNDS'
            OR EXISTS (SELECT 1 FROM transaction_account_effect WHERE financial_transaction_id = NEW.id)
            OR EXISTS (SELECT 1 FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) THEN
            RAISE EXCEPTION 'Invalid failed transfer' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF source.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR destination.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR (SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = NEW.id) <> 2
        OR NOT EXISTS (SELECT 1 FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
            AND account_id = source.id AND direction = 'DEBIT' AND amount = debit_total AND resulting_balance = source.balance)
        OR NOT EXISTS (SELECT 1 FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
            AND account_id = destination.id AND direction = 'CREDIT' AND amount = NEW.amount AND resulting_balance = destination.balance)
        THEN
        RAISE EXCEPTION 'Invalid transfer account effects' USING ERRCODE = '23514';
    END IF;

    cross_branch := source.branch_id <> destination.branch_id;
    source_deposit_decrease := CASE WHEN cross_branch THEN debit_total ELSE NEW.fee_amount END;
    source_liability := 'CUSTOMER_DEPOSIT_LIABILITY:' || source.branch_id;
    source_backing := 'CUSTOMER_DEPOSIT_BACKING:' || source.branch_id;
    destination_liability := 'CUSTOMER_DEPOSIT_LIABILITY:' || destination.branch_id;
    destination_backing := 'CUSTOMER_DEPOSIT_BACKING:' || destination.branch_id;

    IF EXISTS (
        WITH expected(code, side, amount) AS (
            SELECT source_liability, 'DEBIT', debit_total
            UNION ALL SELECT destination_liability, 'CREDIT', NEW.amount
            UNION ALL SELECT source_backing, 'CREDIT', source_deposit_decrease WHERE cross_branch OR charges_fee
            UNION ALL SELECT destination_backing, 'DEBIT', NEW.amount WHERE cross_branch
            UNION ALL SELECT 'TRANSFER_FEE_BACKING', 'DEBIT', NEW.fee_amount WHERE charges_fee
            UNION ALL SELECT 'FEE_INCOME', 'CREDIT', NEW.fee_amount WHERE charges_fee
        ), actual AS (
            SELECT CASE WHEN a.status = 'ACTIVE' THEN a.account_code END, e.entry_type, e.amount
            FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id = NEW.id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    )
        OR (charges_fee AND (SELECT count(*) FROM ledger_account
            WHERE account_code IN ('TRANSFER_FEE_BACKING', 'FEE_INCOME')
                AND balance_change_transaction_id = NEW.recording_transaction_id) <> 2)
    THEN
        RAISE EXCEPTION 'Invalid transfer journal' USING ERRCODE = '23514';
    END IF;

    IF (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <>
        (CASE WHEN cross_branch THEN 2 WHEN charges_fee THEN 1 ELSE 0 END)
        OR ((cross_branch OR charges_fee) AND NOT EXISTS (
            SELECT 1 FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = source.branch_id AND m.direction = 'DECREASE'
                AND m.amount = source_deposit_decrease AND m.resulting_position = p.customer_deposit_position
                AND p.deposit_change_transaction_id = NEW.recording_transaction_id))
        OR (cross_branch AND NOT EXISTS (
            SELECT 1 FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = destination.branch_id AND m.direction = 'INCREASE'
                AND m.amount = NEW.amount AND m.resulting_position = p.customer_deposit_position
                AND p.deposit_change_transaction_id = NEW.recording_transaction_id)) THEN
        RAISE EXCEPTION 'Invalid transfer branch effects' USING ERRCODE = '23514';
    END IF;

    IF EXISTS (
        SELECT 1 FROM branch_financial_position p
        LEFT JOIN ledger_account backing ON backing.account_code = 'CUSTOMER_DEPOSIT_BACKING:' || p.branch_id
        LEFT JOIN ledger_account liability ON liability.account_code = 'CUSTOMER_DEPOSIT_LIABILITY:' || p.branch_id
        WHERE p.branch_id IN (source.branch_id, destination.branch_id)
            AND (backing.balance IS DISTINCT FROM p.customer_deposit_position
                OR liability.balance IS DISTINCT FROM p.customer_deposit_position)
    ) THEN
        RAISE EXCEPTION 'Transfer does not reconcile to branch deposits' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_account_transfer_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.transaction_type = 'ACCOUNT_TRANSFER') EXECUTE FUNCTION validate_account_transfer();
