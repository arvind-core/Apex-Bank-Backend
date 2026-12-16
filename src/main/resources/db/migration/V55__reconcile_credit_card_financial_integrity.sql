-- Preserve published migration checksums. Recover open V53 terms only from dated policy history.
CREATE INDEX ix_configuration_history_effective_policy
    ON configuration_history (setting_key, changed_at DESC, version DESC);

CREATE TEMP TABLE credit_card_migration_terms ON COMMIT DROP AS
SELECT c.id, c.billed_at, c.minimum_due_percentage AS recorded_rate,
       c.cycle_end_date, c.due_date, h.version,
       coalesce((h.value #>> '{billing,minimumDuePercentage}')::numeric, 5) AS original_rate,
       (h.value #>> '{billing,statementDay}')::integer AS statement_day,
       (h.value #>> '{billing,dueDateOffsetDays}')::integer AS due_offset
FROM credit_card_billing_cycle c
LEFT JOIN LATERAL (
    SELECT version, value FROM configuration_history
    WHERE setting_key = 'creditCardPolicy' AND changed_at <= c.created_at
    ORDER BY changed_at DESC, version DESC LIMIT 1
) h ON true
WHERE c.status = 'OPEN' OR c.billed_at IS NOT NULL;

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM credit_card_migration_terms
        WHERE version IS NULL OR statement_day IS NULL OR due_offset IS NULL
            OR due_date <> cycle_end_date + due_offset
            OR cycle_end_date <> least(
                date_trunc('month', cycle_end_date)::date + (statement_day - 1),
                (date_trunc('month', cycle_end_date) + interval '1 month' - interval '1 day')::date)) THEN
        RAISE EXCEPTION 'Cannot establish original credit-card billing terms from policy history'
            USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT 1 FROM credit_card_migration_terms
        WHERE billed_at IS NOT NULL AND recorded_rate IS DISTINCT FROM original_rate) THEN
        RAISE EXCEPTION 'Billed credit-card terms disagree with policy history; authorized reconciliation is required'
            USING ERRCODE = '23514';
    END IF;
END;
$$;

ALTER TABLE credit_card_billing_cycle DISABLE TRIGGER immutable_credit_card_assessment;
UPDATE credit_card_billing_cycle c SET minimum_due_percentage = t.original_rate
FROM credit_card_migration_terms t
WHERE c.id = t.id AND c.status = 'OPEN' AND c.minimum_due_percentage IS DISTINCT FROM t.original_rate;
ALTER TABLE credit_card_billing_cycle ENABLE TRIGGER immutable_credit_card_assessment;

CREATE INDEX ix_credit_card_elapsed_open_cycle ON credit_card_billing_cycle (cycle_end_date, id)
    WHERE status = 'OPEN';

ALTER TABLE credit_card_billing_cycle
    ADD COLUMN assessment_transaction_id UUID UNIQUE,
    ADD CONSTRAINT fk_billed_assessment_transaction FOREIGN KEY (assessment_transaction_id, credit_card_id)
        REFERENCES financial_transaction (id, credit_card_id);

CREATE FUNCTION is_credit_card_ledger_position(code TEXT) RETURNS BOOLEAN LANGUAGE SQL IMMUTABLE AS $$
    SELECT code IN ('CREDIT_CARD_RECEIVABLES', 'CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY', 'CREDIT_CARD_REPAYMENT_BACKING',
        'REWARDS_EXPENSE', 'REWARDS_LIABILITY', 'INTEREST_INCOME')
$$;

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM ledger_account a LEFT JOIN ledger_entry e ON e.ledger_account_id = a.id
        LEFT JOIN financial_transaction f ON f.id = e.financial_transaction_id
        WHERE is_credit_card_ledger_position(a.account_code)
        GROUP BY a.id
        HAVING a.balance <> coalesce(sum(CASE WHEN (a.account_type IN ('ASSET', 'EXPENSE')) = (e.entry_type = 'DEBIT')
            THEN e.amount ELSE -e.amount END), 0)
            OR count(*) FILTER (WHERE e.id IS NOT NULL AND f.transaction_type NOT LIKE 'CREDIT_CARD_%') <> 0
    ) THEN
        RAISE EXCEPTION 'Existing credit-card ledger positions require reconciliation' USING ERRCODE = '23514';
    END IF;
END;
$$;

CREATE OR REPLACE FUNCTION validate_credit_card_purchase_ledger_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    net NUMERIC;
    dedicated BOOLEAN := is_credit_card_ledger_position(NEW.account_code);
BEGIN
    IF dedicated OR EXISTS (SELECT 1 FROM financial_transaction WHERE transaction_type LIKE 'CREDIT_CARD_%'
                AND recording_transaction_id = pg_current_xact_id()) THEN
        SELECT coalesce(sum(CASE WHEN (NEW.account_type IN ('ASSET', 'EXPENSE')) = (e.entry_type = 'DEBIT')
            THEN e.amount ELSE -e.amount END), 0)
        INTO net FROM ledger_entry e JOIN financial_transaction f ON f.id = e.financial_transaction_id
            WHERE f.recording_transaction_id = pg_current_xact_id() AND e.ledger_account_id = NEW.id
                AND (NOT dedicated OR f.transaction_type LIKE 'CREDIT_CARD_%');
        IF OLD.balance_change_transaction_id = pg_current_xact_id() OR NEW.balance - OLD.balance <> net THEN
            RAISE EXCEPTION 'Credit card ledger change requires matching entries' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION guard_dedicated_credit_card_entry() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM ledger_account a CROSS JOIN financial_transaction f
        WHERE a.id = NEW.ledger_account_id AND f.id = NEW.financial_transaction_id
            AND is_credit_card_ledger_position(a.account_code) AND f.transaction_type NOT LIKE 'CREDIT_CARD_%') THEN
        RAISE EXCEPTION 'This ledger position requires a credit card event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_dedicated_credit_card_ledger_entry BEFORE INSERT ON ledger_entry
    FOR EACH ROW EXECUTE FUNCTION guard_dedicated_credit_card_entry();

CREATE OR REPLACE FUNCTION validate_credit_card_activity() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    source account%ROWTYPE;
    debit_a TEXT;
    debit_b TEXT;
    credit_a TEXT;
    credit_b TEXT;
    part_a NUMERIC;
    part_b NUMERIC;
    allocation_total NUMERIC;
BEGIN
    IF NEW.status <> 'SUCCESS' THEN
        RETURN NEW;
    END IF;
    part_a := NEW.amount;
    part_b := 0;
    CASE NEW.transaction_type
        WHEN 'CREDIT_CARD_PAYMENT' THEN
            SELECT * INTO STRICT source FROM account WHERE id = NEW.credit_card_payment_source_id;
            debit_a := 'CUSTOMER_DEPOSIT_LIABILITY:' || source.branch_id;
            debit_b := 'CREDIT_CARD_REPAYMENT_BACKING';
            credit_a := 'CREDIT_CARD_RECEIVABLES';
            credit_b := 'CUSTOMER_DEPOSIT_BACKING:' || source.branch_id;
            part_b := NEW.amount;
            IF source.status <> 'ACTIVE' OR source.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
                OR (SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = NEW.id) <> 1
                OR NOT EXISTS (SELECT 1 FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
                    AND account_id = source.id AND direction = 'DEBIT' AND amount = NEW.amount AND resulting_balance = source.balance)
                OR (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 1
                OR NOT EXISTS (SELECT 1 FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
                    WHERE m.financial_transaction_id = NEW.id AND m.branch_id = source.branch_id
                        AND m.position_type = 'CUSTOMER_DEPOSIT_POSITION' AND m.direction = 'DECREASE'
                        AND m.amount = NEW.amount AND m.resulting_position = p.customer_deposit_position
                        AND p.deposit_change_transaction_id = NEW.recording_transaction_id
                        AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = debit_a)
                        AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = credit_b))
            THEN
                RAISE EXCEPTION 'Credit card payment effects do not reconcile' USING ERRCODE = '23514';
            END IF;
            allocation_total := NEW.amount;
        WHEN 'CREDIT_CARD_ASSESSMENT' THEN
            debit_a := 'CREDIT_CARD_RECEIVABLES';
            credit_a := 'INTEREST_INCOME';
            credit_b := 'FEE_INCOME';
            part_a := NEW.amount - NEW.credit_card_late_fee;
            part_b := NEW.credit_card_late_fee;
        WHEN 'CREDIT_CARD_REWARD_EARN' THEN
            debit_a := 'REWARDS_EXPENSE';
            credit_a := 'REWARDS_LIABILITY';
        WHEN 'CREDIT_CARD_REWARD_REDEEM' THEN
            debit_a := 'REWARDS_LIABILITY';
            credit_a := 'CREDIT_CARD_RECEIVABLES';
            credit_b := 'CUSTOMER_CREDIT_CARD_BALANCE_LIABILITY';
            part_a := NEW.credit_card_debt_reduction;
            part_b := NEW.amount - part_a;
            allocation_total := part_a;
        WHEN 'CREDIT_CARD_REWARD_EXPIRY' THEN
            debit_a := 'REWARDS_LIABILITY';
            credit_a := 'REWARDS_EXPENSE';
    END CASE;
    IF NEW.transaction_type IN ('CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT', 'CREDIT_CARD_REWARD_REDEEM')
        AND NOT EXISTS (SELECT 1 FROM credit_card WHERE id = NEW.credit_card_id
            AND balance_change_transaction_id = NEW.recording_transaction_id) THEN
        RAISE EXCEPTION 'Credit card event is missing its card balance change' USING ERRCODE = '23514';
    END IF;
    IF NEW.transaction_type = 'CREDIT_CARD_ASSESSMENT' AND NOT EXISTS (
        SELECT 1 FROM credit_card_billing_cycle receiving
        JOIN credit_card_billing_cycle assessed ON assessed.assessment_transaction_id = NEW.id
        WHERE receiving.id = NEW.credit_card_billing_cycle_id
            AND receiving.status = 'OPEN' AND receiving.collectible_change_transaction_id = NEW.recording_transaction_id
            AND assessed.credit_card_id = NEW.credit_card_id AND assessed.billed_at IS NOT NULL
            AND assessed.id <> receiving.id AND assessed.assessed_interest + assessed.assessed_late_fee = NEW.amount
            AND assessed.assessed_late_fee = NEW.credit_card_late_fee
    ) THEN
        RAISE EXCEPTION 'A credit card assessment requires its billed cycle and current cycle charges' USING ERRCODE = '23514';
    END IF;
    IF allocation_total IS NOT NULL AND (allocation_total <> (
        SELECT coalesce(sum(principal_amount + charge_amount), 0)
        FROM credit_card_cycle_payment_allocation WHERE financial_transaction_id = NEW.id
    ) OR EXISTS (
        SELECT 1 FROM credit_card_cycle_payment_allocation a JOIN credit_card_billing_cycle c
            ON c.id = a.credit_card_billing_cycle_id
        WHERE a.financial_transaction_id = NEW.id AND c.collectible_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
    )) THEN
        RAISE EXCEPTION 'Credit card allocation total does not reconcile' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
        WHERE e.financial_transaction_id = NEW.id AND (
            a.status <> 'ACTIVE' OR a.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        )) OR EXISTS (
        WITH expected(code, side, amount) AS (
            SELECT debit_a, 'DEBIT', NEW.amount
            UNION ALL SELECT debit_b, 'DEBIT', NEW.amount WHERE debit_b IS NOT NULL
            UNION ALL SELECT credit_a, 'CREDIT', part_a WHERE part_a > 0
            UNION ALL SELECT credit_b, 'CREDIT', part_b WHERE part_b > 0
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id = NEW.id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) THEN
        RAISE EXCEPTION 'Invalid credit card journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

-- The original V54 assessments stay immutable. Every new assessment must prove its cutoff
-- amounts and, when there is a charge, link the source statement to its same-transaction event.
CREATE FUNCTION validate_credit_card_assessment_transition() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    late_total NUMERIC;
    late_principal NUMERIC;
    cutoff TIMESTAMPTZ := (NEW.due_date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata';
BEGIN
    IF OLD.assessed_at IS NOT NULL OR NEW.assessed_at IS NULL THEN
        RAISE EXCEPTION 'Credit card assessment linkage is immutable' USING ERRCODE = '23514';
    END IF;
    SELECT coalesce(sum(principal_amount + charge_amount), 0), coalesce(sum(principal_amount), 0)
    INTO late_total, late_principal FROM credit_card_cycle_payment_allocation
    WHERE credit_card_billing_cycle_id = NEW.id AND allocated_at >= cutoff;
    IF NEW.paid_at_cutoff <> NEW.paid_amount - late_total
        OR NEW.principal_at_cutoff <> NEW.remaining_principal + late_principal
        OR (NEW.assessment_transaction_id IS NULL) <> (NEW.assessed_interest + NEW.assessed_late_fee = 0)
        OR NEW.assessment_transaction_id IS NOT NULL AND NOT EXISTS (
            SELECT FROM financial_transaction WHERE id = NEW.assessment_transaction_id
                AND transaction_type = 'CREDIT_CARD_ASSESSMENT' AND status = 'SUCCESS'
                AND recording_transaction_id = pg_current_xact_id() AND transaction_at >= cutoff
        ) THEN
        RAISE EXCEPTION 'Credit card assessment must reconcile to its billed cycle and posting' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_credit_card_assessment_transition
    AFTER UPDATE ON credit_card_billing_cycle DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN ((OLD.assessed_at, OLD.assessment_transaction_id) IS DISTINCT FROM (NEW.assessed_at, NEW.assessment_transaction_id))
    EXECUTE FUNCTION validate_credit_card_assessment_transition();

CREATE FUNCTION guard_initial_credit_card_cycle_assessment() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.assessed_at IS NOT NULL OR NEW.assessment_transaction_id IS NOT NULL THEN
        RAISE EXCEPTION 'Credit card cycles must be assessed after creation' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_initial_credit_card_cycle_assessment BEFORE INSERT ON credit_card_billing_cycle
    FOR EACH ROW EXECUTE FUNCTION guard_initial_credit_card_cycle_assessment();

ALTER TABLE credit_card_billing_cycle ADD COLUMN automatic_attempt_transaction_id XID8;

CREATE FUNCTION mark_credit_card_automatic_attempt() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.automatic_payment_attempted_at IS NOT NULL THEN
            RAISE EXCEPTION 'Credit card cycles must be created before attempting automatic payment' USING ERRCODE = '23514';
        END IF;
        NEW.automatic_attempt_transaction_id := NULL;
    ELSIF NEW.automatic_payment_attempted_at IS DISTINCT FROM OLD.automatic_payment_attempted_at THEN
        NEW.automatic_attempt_transaction_id := pg_current_xact_id();
    ELSE
        NEW.automatic_attempt_transaction_id := OLD.automatic_attempt_transaction_id;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER mark_credit_card_automatic_attempt BEFORE INSERT OR UPDATE ON credit_card_billing_cycle
    FOR EACH ROW EXECUTE FUNCTION mark_credit_card_automatic_attempt();

CREATE FUNCTION validate_credit_card_automatic_attempt() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    event_count BIGINT;
    expected_events BIGINT := (NEW.automatic_payment_outcome IN ('PAID', 'INSUFFICIENT_FUNDS'))::integer;
    attempted_date DATE := (NEW.automatic_payment_attempted_at AT TIME ZONE 'Asia/Kolkata')::date;
BEGIN
    SELECT count(*) INTO event_count FROM financial_transaction
    WHERE credit_card_billing_cycle_id = NEW.id AND transaction_type = 'CREDIT_CARD_PAYMENT'
        AND payment_method = 'CREDIT_CARD_AUTOMATIC_PAYMENT'
        AND recording_transaction_id = pg_current_xact_id()
        AND ((status = 'SUCCESS' AND NEW.automatic_payment_outcome = 'PAID')
            OR (status = 'FAILED' AND NEW.automatic_payment_outcome = 'INSUFFICIENT_FUNDS' AND failure_reason = 'INSUFFICIENT_FUNDS'));
    IF event_count <> expected_events OR attempted_date < NEW.due_date
        OR (NEW.automatic_payment_outcome = 'MISSED_WINDOW' AND attempted_date = NEW.due_date)
        OR (NEW.automatic_payment_outcome NOT IN ('ALREADY_PAID', 'MISSED_WINDOW') AND attempted_date <> NEW.due_date) THEN
        RAISE EXCEPTION 'Automatic credit card attempt requires matching outcome and financial event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_credit_card_automatic_attempt
    AFTER UPDATE ON credit_card_billing_cycle DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (OLD.automatic_payment_attempted_at IS DISTINCT FROM NEW.automatic_payment_attempted_at)
    EXECUTE FUNCTION validate_credit_card_automatic_attempt();

CREATE FUNCTION validate_credit_card_automatic_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM credit_card_billing_cycle c JOIN credit_card card ON card.id = c.credit_card_id
        WHERE c.id = NEW.credit_card_billing_cycle_id AND c.credit_card_id = NEW.credit_card_id
            AND card.automatic_payment_account_id = NEW.credit_card_payment_source_id
            AND c.automatic_attempt_transaction_id = NEW.recording_transaction_id
            AND (NEW.transaction_at AT TIME ZONE 'Asia/Kolkata')::date = c.due_date
            AND ((NEW.status = 'SUCCESS' AND c.automatic_payment_outcome = 'PAID')
                OR (NEW.status = 'FAILED' AND c.automatic_payment_outcome = 'INSUFFICIENT_FUNDS'))) THEN
        RAISE EXCEPTION 'Automatic credit card payment has no matching due-day attempt' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_credit_card_automatic_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.transaction_type = 'CREDIT_CARD_PAYMENT' AND NEW.payment_method = 'CREDIT_CARD_AUTOMATIC_PAYMENT')
    EXECUTE FUNCTION validate_credit_card_automatic_event();
