ALTER TABLE financial_transaction
    DROP CONSTRAINT chk_financial_transaction_type,
    DROP CONSTRAINT chk_transfer_fee_amount,
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE')
    ),
    ADD CONSTRAINT chk_financial_transaction_fee_amount CHECK (
        fee_amount BETWEEN 0 AND 99999999999999999.99 AND fee_amount = trunc(fee_amount, 2)
        AND (transaction_type IN ('ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE') AND status = 'SUCCESS' OR fee_amount = 0)
    ),
    ADD COLUMN debit_card_id UUID,
    ADD COLUMN purchase_account_id UUID,
    ADD COLUMN merchant_category VARCHAR(40),
    ADD COLUMN is_international BOOLEAN,
    ADD COLUMN online_purchase BOOLEAN,
    ADD COLUMN applied_fee_rate NUMERIC,
    ADD CONSTRAINT fk_financial_purchase_card_account FOREIGN KEY (debit_card_id, purchase_account_id)
        REFERENCES debit_card (id, account_id),
    ADD CONSTRAINT chk_debit_card_purchase_fields CHECK (
        (transaction_type = 'DEBIT_CARD_PURCHASE' AND status = 'SUCCESS'
            AND payment_method IS NOT NULL AND payment_method = 'DEBIT_CARD'
            AND debit_card_id IS NOT NULL AND purchase_account_id IS NOT NULL
            AND merchant_category IS NOT NULL AND merchant_category COLLATE "C" ~ '^[A-Z][A-Z0-9_]{0,39}$'
            AND is_international IS NOT NULL AND online_purchase IS NOT NULL
            AND applied_fee_rate IS NOT NULL AND applied_fee_rate BETWEEN 0 AND 100
            AND applied_fee_rate = trunc(applied_fee_rate, 4)
            AND (is_international OR applied_fee_rate = 0)
            AND fee_amount = round(amount * applied_fee_rate / 100, 2))
        OR (transaction_type <> 'DEBIT_CARD_PURCHASE' AND debit_card_id IS NULL AND purchase_account_id IS NULL
            AND merchant_category IS NULL AND is_international IS NULL AND online_purchase IS NULL
            AND applied_fee_rate IS NULL)
    );

CREATE UNIQUE INDEX uk_debit_card_purchase_recording_transaction ON financial_transaction (recording_transaction_id)
    WHERE transaction_type = 'DEBIT_CARD_PURCHASE';
CREATE INDEX ix_financial_debit_card_history ON financial_transaction (debit_card_id, transaction_at DESC, id DESC)
    WHERE transaction_type = 'DEBIT_CARD_PURCHASE';
CREATE INDEX ix_financial_debit_card_monthly_usage ON financial_transaction (purchase_account_id, transaction_at)
    INCLUDE (amount, is_international) WHERE transaction_type = 'DEBIT_CARD_PURCHASE' AND status = 'SUCCESS';

ALTER TABLE ledger_account ADD CONSTRAINT chk_debit_card_purchase_ledger_accounts CHECK (
    (account_code <> 'CARD_PURCHASE_BACKING' OR (account_type = 'ASSET' AND branch_id IS NULL AND balance >= 0))
    AND (account_code <> 'MERCHANT_SETTLEMENT_CLEARING' OR (account_type = 'LIABILITY' AND branch_id IS NULL AND balance >= 0))
);

INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at)
VALUES (gen_random_uuid(), 'CARD_PURCHASE_BACKING', 'Card Purchase Backing', 'ASSET', 'ACTIVE', 0,
            statement_timestamp(), statement_timestamp()),
       (gen_random_uuid(), 'MERCHANT_SETTLEMENT_CLEARING', 'Merchant Settlement Clearing', 'LIABILITY', 'ACTIVE', 0,
            statement_timestamp(), statement_timestamp());

CREATE OR REPLACE FUNCTION guard_transaction_account_effect_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE')) THEN
        RAISE EXCEPTION 'Financial event cannot change a customer account balance' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_branch_movement_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND ((transaction_type = 'BRANCH_INITIAL_FUNDING' AND NEW.position_type = 'BRANCH_FUNDS')
            OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE')
                AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION validate_debit_card_purchase() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    source account%ROWTYPE;
    card debit_card%ROWTYPE;
    debit_total NUMERIC := NEW.amount + NEW.fee_amount;
    backing_code TEXT;
    liability_code TEXT;
BEGIN
    SELECT * INTO STRICT source FROM account WHERE id = NEW.purchase_account_id;
    SELECT * INTO STRICT card FROM debit_card WHERE id = NEW.debit_card_id;
    IF source.status <> 'ACTIVE' OR card.status <> 'ACTIVE' OR NEW.transaction_at >= card.expires_at
        OR NEW.transaction_at < card.activated_at OR card.pin_revision IS NULL
        OR (NEW.is_international AND NOT card.international_enabled) OR (NEW.online_purchase AND NOT card.online_enabled)
        OR source.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR (SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (SELECT 1 FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
            AND account_id = source.id AND direction = 'DEBIT' AND amount = debit_total AND resulting_balance = source.balance)
    THEN
        RAISE EXCEPTION 'Invalid debit card purchase account effects' USING ERRCODE = '23514';
    END IF;

    IF (SELECT count(*) FROM transaction_party WHERE financial_transaction_id = NEW.id) <> 3
        OR NOT EXISTS (SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
            AND party_type = 'DEBIT_CARD' AND party_reference = card.id::TEXT
            AND display_snapshot = '************' || card.last_four)
        OR NOT EXISTS (SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
            AND party_type = 'ACCOUNT' AND party_reference = source.id::TEXT)
        OR NOT EXISTS (SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
            AND party_type = 'EXTERNAL_MERCHANT' AND party_reference = 'SIMULATED')
    THEN
        RAISE EXCEPTION 'Invalid debit card purchase parties' USING ERRCODE = '23514';
    END IF;

    IF (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (SELECT 1 FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = source.branch_id
                AND m.position_type = 'CUSTOMER_DEPOSIT_POSITION' AND m.direction = 'DECREASE'
                AND m.amount = debit_total AND m.resulting_position = p.customer_deposit_position
                AND p.deposit_change_transaction_id = NEW.recording_transaction_id)
    THEN
        RAISE EXCEPTION 'Invalid debit card purchase branch effects' USING ERRCODE = '23514';
    END IF;

    backing_code := 'CUSTOMER_DEPOSIT_BACKING:' || source.branch_id;
    liability_code := 'CUSTOMER_DEPOSIT_LIABILITY:' || source.branch_id;
    IF EXISTS (
        WITH expected(code, side, amount) AS (
            SELECT liability_code, 'DEBIT', debit_total
            UNION ALL SELECT 'MERCHANT_SETTLEMENT_CLEARING', 'CREDIT', NEW.amount
            UNION ALL SELECT 'FEE_INCOME', 'CREDIT', NEW.fee_amount WHERE NEW.fee_amount > 0
            UNION ALL SELECT backing_code, 'CREDIT', debit_total
            UNION ALL SELECT 'CARD_PURCHASE_BACKING', 'DEBIT', debit_total
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
             WHERE e.financial_transaction_id = NEW.id AND a.status = 'ACTIVE'
                AND a.balance_change_transaction_id = NEW.recording_transaction_id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR (SELECT count(*) FROM ledger_entry WHERE financial_transaction_id = NEW.id) <>
        (CASE WHEN NEW.fee_amount > 0 THEN 5 ELSE 4 END) OR EXISTS (
        SELECT 1 FROM branch_financial_position p
        LEFT JOIN ledger_account backing ON backing.account_code = backing_code
        LEFT JOIN ledger_account liability ON liability.account_code = liability_code
        WHERE p.branch_id = source.branch_id AND (backing.balance IS DISTINCT FROM p.customer_deposit_position
            OR liability.balance IS DISTINCT FROM p.customer_deposit_position)
    ) THEN
        RAISE EXCEPTION 'Invalid debit card purchase journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_debit_card_purchase_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.transaction_type = 'DEBIT_CARD_PURCHASE') EXECUTE FUNCTION validate_debit_card_purchase();

CREATE FUNCTION validate_debit_card_purchase_ledger_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    purchase UUID;
    net NUMERIC;
BEGIN
    SELECT id INTO purchase FROM financial_transaction
        WHERE transaction_type = 'DEBIT_CARD_PURCHASE' AND recording_transaction_id = pg_current_xact_id();
    IF purchase IS NOT NULL THEN
        SELECT coalesce(sum(CASE WHEN (NEW.account_type IN ('ASSET', 'EXPENSE')) = (entry_type = 'DEBIT')
            THEN amount ELSE -amount END), 0)
        INTO net FROM ledger_entry WHERE financial_transaction_id = purchase AND ledger_account_id = NEW.id;
        IF OLD.balance_change_transaction_id = pg_current_xact_id() OR NEW.balance - OLD.balance <> net THEN
            RAISE EXCEPTION 'Debit card purchase ledger change requires matching entries' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_debit_card_purchase_ledger_change
    AFTER UPDATE OF balance ON ledger_account DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance) EXECUTE FUNCTION validate_debit_card_purchase_ledger_change();
