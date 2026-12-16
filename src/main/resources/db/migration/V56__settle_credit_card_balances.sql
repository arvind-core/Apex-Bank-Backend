ALTER TABLE financial_transaction
    DROP CONSTRAINT chk_financial_transaction_type,
    ADD COLUMN credit_card_settlement_account_id UUID,
    ADD CONSTRAINT fk_credit_settlement_destination_owner FOREIGN KEY (credit_card_settlement_account_id, credit_card_customer_id)
        REFERENCES account (id, customer_id),
    ADD CONSTRAINT chk_credit_settlement_fields CHECK (
        (transaction_type = 'CREDIT_CARD_CREDIT_SETTLEMENT') = (credit_card_settlement_account_id IS NOT NULL)
        AND (credit_card_settlement_account_id IS NULL OR (
            status = 'SUCCESS' AND credit_card_billing_cycle_id IS NULL AND payment_method IS NULL
        ))
    ),
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT',
            'CREDIT_CARD_REWARD_EARN', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY', 'CREDIT_CARD_CREDIT_SETTLEMENT')
    );

ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK', 'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN',
        'ADMIN_REISSUE_INVITATION', 'EMPLOYEE_CHANGE_PASSWORD', 'CUSTOMER_ACCOUNT_SUSPENSION',
        'CUSTOMER_ACCOUNT_REACTIVATION', 'CUSTOMER_TRANSFER_AUTHORIZATION',
        'CUSTOMER_BENEFICIARY_CREATION', 'CUSTOMER_UPI_PIN_MANAGEMENT', 'CUSTOMER_DEBIT_CARD_ACTIVATION',
        'CUSTOMER_DEBIT_CARD_PIN_MANAGEMENT', 'CUSTOMER_DEBIT_CARD_SERVICING',
        'CUSTOMER_CREDIT_CARD_ACTIVATION', 'CUSTOMER_CREDIT_CARD_PIN', 'CUSTOMER_CREDIT_CARD_CONTROLS',
        'CUSTOMER_CREDIT_CARD_BLOCK', 'CUSTOMER_CREDIT_CARD_UNBLOCK', 'CUSTOMER_CREDIT_CARD_PURCHASE',
        'CUSTOMER_CREDIT_CARD_LIMIT', 'CUSTOMER_CREDIT_CARD_AUTOPAY', 'CUSTOMER_CREDIT_CARD_REPAYMENT',
        'CUSTOMER_CREDIT_CARD_CREDIT_SETTLEMENT')
);

CREATE OR REPLACE FUNCTION guard_transaction_account_effect_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT')) THEN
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
            OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT')
                AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION validate_credit_card_balance_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    event financial_transaction%ROWTYPE;
    outstanding_delta NUMERIC;
    credit_delta NUMERIC;
BEGIN
    SELECT * INTO event FROM financial_transaction
        WHERE recording_transaction_id = pg_current_xact_id() AND status = 'SUCCESS' AND credit_card_id = NEW.id
        AND transaction_type IN ('CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_CREDIT_SETTLEMENT');
    IF NOT FOUND OR OLD.balance_change_transaction_id = pg_current_xact_id() THEN
        RAISE EXCEPTION 'Credit card financial balance change requires a matching event' USING ERRCODE = '23514';
    END IF;
    outstanding_delta := CASE event.transaction_type
        WHEN 'CREDIT_CARD_PURCHASE' THEN event.amount + event.fee_amount - event.credit_balance_applied_amount
        WHEN 'CREDIT_CARD_PAYMENT' THEN -event.amount
        WHEN 'CREDIT_CARD_ASSESSMENT' THEN event.amount
        WHEN 'CREDIT_CARD_REWARD_REDEEM' THEN -event.credit_card_debt_reduction ELSE 0 END;
    credit_delta := CASE event.transaction_type
        WHEN 'CREDIT_CARD_PURCHASE' THEN -event.credit_balance_applied_amount
        WHEN 'CREDIT_CARD_CREDIT_SETTLEMENT' THEN -event.amount
        WHEN 'CREDIT_CARD_REWARD_REDEEM' THEN event.amount - event.credit_card_debt_reduction ELSE 0 END;
    IF NEW.outstanding_amount - OLD.outstanding_amount <> outstanding_delta
        OR NEW.credit_balance - OLD.credit_balance <> credit_delta
        OR event.transaction_type = 'CREDIT_CARD_CREDIT_SETTLEMENT'
            AND (OLD.outstanding_amount <> 0 OR NEW.credit_balance <> 0) THEN
        RAISE EXCEPTION 'Credit card balances do not reconcile to the event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION validate_credit_card_balance_settlement() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    destination account%ROWTYPE;
    liability_code TEXT;
    backing_code TEXT;
BEGIN
    SELECT * INTO STRICT destination FROM account WHERE id = NEW.credit_card_settlement_account_id;
    liability_code := 'CUSTOMER_DEPOSIT_LIABILITY:' || destination.branch_id;
    backing_code := 'CUSTOMER_DEPOSIT_BACKING:' || destination.branch_id;
    IF destination.status <> 'ACTIVE' OR destination.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR NOT EXISTS (SELECT FROM credit_card WHERE id = NEW.credit_card_id AND status <> 'CLOSED' AND credit_balance = 0
            AND outstanding_amount = 0 AND balance_change_transaction_id = NEW.recording_transaction_id)
        OR (SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (SELECT FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
            AND account_id = destination.id AND direction = 'CREDIT' AND amount = NEW.amount AND resulting_balance = destination.balance)
        OR (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (SELECT FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = destination.branch_id
                AND m.position_type = 'CUSTOMER_DEPOSIT_POSITION' AND m.direction = 'INCREASE'
                AND m.amount = NEW.amount AND m.resulting_position = p.customer_deposit_position
                AND p.deposit_change_transaction_id = NEW.recording_transaction_id
                AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = liability_code)
                AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = backing_code))
        OR NOT EXISTS (SELECT FROM central_ledger_movement m CROSS JOIN ledger_account a
            WHERE m.financial_transaction_id = NEW.id AND a.account_code = 'CENTRAL_FUNDING'
                AND m.previous_balance - m.resulting_balance = NEW.amount AND m.resulting_balance = a.balance)
    THEN
        RAISE EXCEPTION 'Credit card settlement balances do not reconcile' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
        WHERE e.financial_transaction_id = NEW.id AND (
            a.status <> 'ACTIVE' OR a.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        )) OR EXISTS (
        WITH expected(code, side, amount) AS (
            VALUES ('CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY', 'DEBIT', NEW.amount),
                (liability_code, 'CREDIT', NEW.amount), (backing_code, 'DEBIT', NEW.amount),
                ('CENTRAL_FUNDING', 'CREDIT', NEW.amount)
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id = NEW.id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) THEN
        RAISE EXCEPTION 'Invalid credit card settlement journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_credit_card_balance_settlement
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.transaction_type = 'CREDIT_CARD_CREDIT_SETTLEMENT')
    EXECUTE FUNCTION validate_credit_card_balance_settlement();
