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
        'CUSTOMER_CREDIT_CARD_LIMIT')
);
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_credit_card_binding CHECK (
    purpose NOT LIKE 'CUSTOMER_CREDIT_CARD_%' OR (
        user_account_id IS NOT NULL AND request_fingerprint IS NOT NULL AND idempotency_key IS NOT NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL
                AND context_payload ?& ARRAY['cardId', 'generation', 'authRevision']
                AND jsonb_typeof(context_payload->'cardId') = 'string'
                AND jsonb_typeof(context_payload->'generation') = 'string'
                AND jsonb_typeof(context_payload->'authRevision') = 'string'))
    )
);

ALTER TABLE ledger_account ADD CONSTRAINT chk_credit_card_purchase_ledger_accounts CHECK (
    (account_code <> 'CREDIT_CARD_RECEIVABLES' OR (account_type = 'ASSET' AND branch_id IS NULL AND balance >= 0))
    AND (account_code <> 'CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY'
        OR (account_type = 'LIABILITY' AND branch_id IS NULL AND balance >= 0))
);
INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at)
VALUES (gen_random_uuid(), 'CREDIT_CARD_RECEIVABLES', 'Credit-Card Receivables', 'ASSET', 'ACTIVE', 0,
            statement_timestamp(), statement_timestamp()),
       (gen_random_uuid(), 'CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY', 'Customer Credit-Card Balance Liability',
            'LIABILITY', 'ACTIVE', 0, statement_timestamp(), statement_timestamp());

ALTER TABLE financial_transaction
    DROP CONSTRAINT chk_financial_transaction_type,
    DROP CONSTRAINT chk_financial_transaction_fee_amount,
    DROP CONSTRAINT chk_debit_card_purchase_fields,
    ADD COLUMN credit_card_id UUID,
    ADD COLUMN credit_card_customer_id UUID,
    ADD COLUMN credit_card_billing_cycle_id UUID,
    ADD COLUMN credit_balance_applied_amount credit_card_money,
    ADD CONSTRAINT fk_financial_credit_card_owner FOREIGN KEY (credit_card_id, credit_card_customer_id)
        REFERENCES credit_card (id, customer_id),
    ADD CONSTRAINT fk_financial_credit_card_cycle FOREIGN KEY (credit_card_billing_cycle_id, credit_card_id)
        REFERENCES credit_card_billing_cycle (id, credit_card_id),
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE')
    ),
    ADD CONSTRAINT chk_financial_transaction_fee_amount CHECK (
        fee_amount BETWEEN 0 AND 99999999999999999.99 AND fee_amount = trunc(fee_amount, 2)
        AND (transaction_type IN ('ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE')
            AND status = 'SUCCESS' OR fee_amount = 0)
    ),
    ADD CONSTRAINT chk_card_purchase_fields CHECK (
        (transaction_type IN ('DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE')
            AND merchant_category IS NOT NULL AND merchant_category COLLATE "C" ~ '^[A-Z][A-Z0-9_]{0,39}$'
            AND is_international IS NOT NULL AND online_purchase IS NOT NULL
            AND applied_fee_rate IS NOT NULL AND applied_fee_rate BETWEEN 0 AND 100
            AND applied_fee_rate = trunc(applied_fee_rate, 4)
            AND (is_international OR applied_fee_rate = 0)
            AND (status = 'FAILED' OR fee_amount = round(amount * applied_fee_rate / 100, 2)))
        OR (transaction_type NOT IN ('DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE')
            AND merchant_category IS NULL AND is_international IS NULL
            AND online_purchase IS NULL AND applied_fee_rate IS NULL)
    ),
    ADD CONSTRAINT chk_debit_card_purchase_fields CHECK (
        (transaction_type = 'DEBIT_CARD_PURCHASE' AND status = 'SUCCESS'
            AND payment_method IS NOT NULL AND payment_method = 'DEBIT_CARD'
            AND debit_card_id IS NOT NULL AND purchase_account_id IS NOT NULL)
        OR (transaction_type <> 'DEBIT_CARD_PURCHASE' AND debit_card_id IS NULL AND purchase_account_id IS NULL)
    ),
    ADD CONSTRAINT chk_credit_card_purchase_fields CHECK (
        (transaction_type = 'CREDIT_CARD_PURCHASE'
            AND payment_method IS NOT NULL AND payment_method = 'CREDIT_CARD'
            AND credit_card_id IS NOT NULL AND credit_card_customer_id IS NOT NULL
            AND credit_card_billing_cycle_id IS NOT NULL AND credit_balance_applied_amount IS NOT NULL
            AND credit_balance_applied_amount <= amount + fee_amount
            AND (status = 'SUCCESS' OR credit_balance_applied_amount = 0 AND failure_reason IS NOT NULL))
        OR (transaction_type <> 'CREDIT_CARD_PURCHASE' AND credit_card_id IS NULL AND credit_card_customer_id IS NULL
            AND credit_card_billing_cycle_id IS NULL AND credit_balance_applied_amount IS NULL)
    );

CREATE INDEX ix_financial_credit_card_history ON financial_transaction (credit_card_id, transaction_at DESC, id DESC)
    WHERE transaction_type = 'CREDIT_CARD_PURCHASE';

ALTER TABLE credit_card ADD COLUMN balance_change_transaction_id XID8;
ALTER TABLE credit_card_billing_cycle ADD COLUMN spending_change_transaction_id XID8;
CREATE UNIQUE INDEX uk_credit_purchase_recording_transaction ON financial_transaction (recording_transaction_id)
    WHERE transaction_type = 'CREDIT_CARD_PURCHASE';

CREATE FUNCTION validate_credit_card_purchase() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    purchase_card credit_card%ROWTYPE;
    cycle credit_card_billing_cycle%ROWTYPE;
    purchase_local_date DATE := (NEW.transaction_at AT TIME ZONE 'Asia/Kolkata')::DATE;
    debt NUMERIC := NEW.amount + NEW.fee_amount - NEW.credit_balance_applied_amount;
BEGIN
    SELECT * INTO STRICT purchase_card FROM credit_card WHERE id = NEW.credit_card_id;
    SELECT * INTO STRICT cycle FROM credit_card_billing_cycle WHERE id = NEW.credit_card_billing_cycle_id;
    IF NEW.status = 'SUCCESS' AND
        (purchase_card.status <> 'ACTIVE' OR NEW.transaction_at >= purchase_card.expires_at
        OR NEW.transaction_at < purchase_card.activated_at OR purchase_card.pin_revision IS NULL
        OR (NEW.is_international AND NOT purchase_card.international_enabled)
        OR (NEW.online_purchase AND NOT purchase_card.online_enabled)
        OR cycle.status <> 'OPEN' OR purchase_local_date < cycle.cycle_start_date OR purchase_local_date >= cycle.cycle_end_date
        OR purchase_card.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR cycle.spending_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id)
    THEN
        RAISE EXCEPTION 'Invalid credit card purchase state' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'SUCCESS' AND EXISTS (
        WITH expected(code, side, amount) AS (
            SELECT 'CREDIT_CARD_RECEIVABLES', 'DEBIT', debt WHERE debt > 0
            UNION ALL SELECT 'CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY', 'DEBIT', NEW.credit_balance_applied_amount
                WHERE NEW.credit_balance_applied_amount > 0
            UNION ALL SELECT 'MERCHANT_SETTLEMENT_CLEARING', 'CREDIT', NEW.amount
            UNION ALL SELECT 'FEE_INCOME', 'CREDIT', NEW.fee_amount WHERE NEW.fee_amount > 0
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
             WHERE e.financial_transaction_id = NEW.id AND a.status = 'ACTIVE'
                AND a.balance_change_transaction_id = NEW.recording_transaction_id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) OR NEW.status = 'SUCCESS' AND (
        (SELECT count(*) FROM ledger_entry WHERE financial_transaction_id = NEW.id) <>
            1 + (debt > 0)::integer + (NEW.credit_balance_applied_amount > 0)::integer + (NEW.fee_amount > 0)::integer
        OR (SELECT count(*) FROM transaction_party WHERE financial_transaction_id = NEW.id) <> 2
        OR NOT EXISTS (SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
            AND party_type = 'CREDIT_CARD' AND party_reference = NEW.credit_card_id::text
            AND display_snapshot = '************' || purchase_card.last_four)
        OR NOT EXISTS (SELECT 1 FROM transaction_party WHERE financial_transaction_id = NEW.id
            AND party_type = 'EXTERNAL_MERCHANT' AND party_reference = 'SIMULATED')
    ) THEN
        RAISE EXCEPTION 'Invalid credit card purchase journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_credit_card_purchase_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (NEW.transaction_type = 'CREDIT_CARD_PURCHASE') EXECUTE FUNCTION validate_credit_card_purchase();

CREATE FUNCTION mark_credit_card_balance_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.outstanding_amount <> 0 OR NEW.credit_balance <> 0 THEN
            RAISE EXCEPTION 'New credit cards must have zero balances' USING ERRCODE = '23514';
        END IF;
        NEW.balance_change_transaction_id := NULL;
    ELSIF (NEW.outstanding_amount, NEW.credit_balance) IS DISTINCT FROM (OLD.outstanding_amount, OLD.credit_balance) THEN
        NEW.balance_change_transaction_id := pg_current_xact_id();
    ELSE
        NEW.balance_change_transaction_id := OLD.balance_change_transaction_id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER mark_credit_card_balance_write
    BEFORE INSERT OR UPDATE ON credit_card FOR EACH ROW EXECUTE FUNCTION mark_credit_card_balance_change();

CREATE FUNCTION mark_credit_card_cycle_spending() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.spending <> 0 OR NEW.remaining_principal <> 0 THEN
            RAISE EXCEPTION 'New cycles cannot contain purchase spending' USING ERRCODE = '23514';
        END IF;
        NEW.spending_change_transaction_id := NULL;
    ELSIF NEW.spending IS DISTINCT FROM OLD.spending THEN
        NEW.spending_change_transaction_id := pg_current_xact_id();
    ELSE
        NEW.spending_change_transaction_id := OLD.spending_change_transaction_id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER mark_credit_card_cycle_spending_write
    BEFORE INSERT OR UPDATE ON credit_card_billing_cycle FOR EACH ROW EXECUTE FUNCTION mark_credit_card_cycle_spending();

CREATE FUNCTION validate_credit_card_balance_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    purchase financial_transaction%ROWTYPE;
BEGIN
    SELECT * INTO purchase FROM financial_transaction
        WHERE recording_transaction_id = pg_current_xact_id() AND transaction_type = 'CREDIT_CARD_PURCHASE'
            AND status = 'SUCCESS' AND credit_card_id = NEW.id;
    IF NOT FOUND OR OLD.balance_change_transaction_id = pg_current_xact_id()
        OR NEW.outstanding_amount - OLD.outstanding_amount <> purchase.amount + purchase.fee_amount - purchase.credit_balance_applied_amount
        OR OLD.credit_balance - NEW.credit_balance <> purchase.credit_balance_applied_amount THEN
        RAISE EXCEPTION 'Credit card financial balance change requires a matching event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_credit_card_balance_change
    AFTER UPDATE ON credit_card DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN ((OLD.outstanding_amount, OLD.credit_balance) IS DISTINCT FROM (NEW.outstanding_amount, NEW.credit_balance))
    EXECUTE FUNCTION validate_credit_card_balance_change();

CREATE FUNCTION validate_credit_card_cycle_spending_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    purchase financial_transaction%ROWTYPE;
BEGIN
    SELECT * INTO purchase FROM financial_transaction
        WHERE recording_transaction_id = pg_current_xact_id() AND transaction_type = 'CREDIT_CARD_PURCHASE'
            AND status = 'SUCCESS' AND credit_card_billing_cycle_id = NEW.id;
    IF NOT FOUND OR OLD.spending_change_transaction_id = pg_current_xact_id()
        OR NEW.spending - OLD.spending <> purchase.amount + purchase.fee_amount
        OR NEW.remaining_principal - OLD.remaining_principal <> purchase.amount + purchase.fee_amount - purchase.credit_balance_applied_amount THEN
        RAISE EXCEPTION 'Credit card cycle spending requires a matching purchase' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_credit_card_cycle_spending_change
    AFTER UPDATE ON credit_card_billing_cycle DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (OLD.spending IS DISTINCT FROM NEW.spending)
    EXECUTE FUNCTION validate_credit_card_cycle_spending_change();

CREATE FUNCTION validate_credit_card_purchase_ledger_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    purchase UUID;
    net NUMERIC;
BEGIN
    SELECT id INTO purchase FROM financial_transaction
        WHERE transaction_type = 'CREDIT_CARD_PURCHASE' AND recording_transaction_id = pg_current_xact_id();
    IF purchase IS NOT NULL THEN
        SELECT coalesce(sum(CASE WHEN (NEW.account_type IN ('ASSET', 'EXPENSE')) = (entry_type = 'DEBIT')
            THEN amount ELSE -amount END), 0)
        INTO net FROM ledger_entry WHERE financial_transaction_id = purchase AND ledger_account_id = NEW.id;
        IF OLD.balance_change_transaction_id = pg_current_xact_id() OR NEW.balance - OLD.balance <> net THEN
            RAISE EXCEPTION 'Credit card purchase ledger change requires matching entries' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_credit_card_purchase_ledger_change
    AFTER UPDATE OF balance ON ledger_account DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance) EXECUTE FUNCTION validate_credit_card_purchase_ledger_change();
