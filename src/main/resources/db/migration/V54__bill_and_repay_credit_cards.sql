ALTER TABLE credit_card_billing_cycle
    ADD COLUMN collectible_change_transaction_id XID8,
    ADD COLUMN minimum_due_percentage NUMERIC NOT NULL DEFAULT 5
        CHECK (minimum_due_percentage BETWEEN 0 AND 100 AND minimum_due_percentage = trunc(minimum_due_percentage, 4)),
    ADD COLUMN automatic_payment_attempted_at TIMESTAMPTZ,
    ADD COLUMN automatic_payment_outcome VARCHAR(32),
    ADD COLUMN assessed_at TIMESTAMPTZ,
    ADD COLUMN minimum_due_missed BOOLEAN,
    ADD COLUMN paid_at_cutoff credit_card_money,
    ADD COLUMN principal_at_cutoff credit_card_money,
    ADD COLUMN applied_interest_rate NUMERIC CHECK (applied_interest_rate BETWEEN 0 AND 100),
    ADD COLUMN configured_late_fee credit_card_money,
    ADD COLUMN assessed_interest credit_card_money,
    ADD COLUMN assessed_late_fee credit_card_money,
    ADD CONSTRAINT chk_credit_card_automatic_payment CHECK (
        (automatic_payment_attempted_at IS NULL) = (automatic_payment_outcome IS NULL)
        AND (automatic_payment_attempted_at IS NULL OR billed_at IS NOT NULL
            AND isfinite(automatic_payment_attempted_at) AND automatic_payment_outcome IN (
                'PAID', 'ALREADY_PAID', 'NO_PAYMENT_ACCOUNT', 'INVALID_PAYMENT_ACCOUNT', 'INSUFFICIENT_FUNDS', 'MISSED_WINDOW'
            ))
    ),
    ADD CONSTRAINT chk_credit_card_cycle_assessment CHECK (
        (assessed_at IS NULL) = (minimum_due_missed IS NULL)
        AND (assessed_at IS NULL) = (paid_at_cutoff IS NULL)
        AND (assessed_at IS NULL) = (principal_at_cutoff IS NULL)
        AND (assessed_at IS NULL) = (applied_interest_rate IS NULL)
        AND (assessed_at IS NULL) = (configured_late_fee IS NULL)
        AND (assessed_at IS NULL) = (assessed_interest IS NULL)
        AND (assessed_at IS NULL) = (assessed_late_fee IS NULL)
        AND (assessed_at IS NULL OR (billed_at IS NOT NULL AND isfinite(assessed_at)
            AND assessed_at >= ((due_date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata')
            AND minimum_due_missed = (paid_at_cutoff < minimum_due)
            AND assessed_interest = round(principal_at_cutoff * applied_interest_rate / 100, 2)
            AND assessed_late_fee = CASE WHEN minimum_due_missed THEN configured_late_fee ELSE 0 END))
    );

UPDATE credit_card_billing_cycle
SET minimum_due_percentage = (SELECT coalesce((credit_card_policy #>> '{billing,minimumDuePercentage}')::numeric, 5)
                              FROM bank_configuration WHERE id = 1)
WHERE status = 'OPEN' AND EXISTS (SELECT 1 FROM bank_configuration WHERE id = 1);

CREATE INDEX ix_credit_cycle_autopay ON credit_card_billing_cycle (due_date, id)
    WHERE billed_at IS NOT NULL AND automatic_payment_attempted_at IS NULL;
CREATE INDEX ix_credit_cycle_assess ON credit_card_billing_cycle (due_date, id)
    WHERE billed_at IS NOT NULL AND assessed_at IS NULL;

ALTER TABLE ledger_account ADD CONSTRAINT chk_credit_card_billing_ledger_accounts CHECK (
    (account_code <> 'CREDIT_CARD_REPAYMENT_BACKING' OR (account_type = 'ASSET' AND branch_id IS NULL AND balance >= 0))
    AND (account_code <> 'INTEREST_INCOME' OR (account_type = 'INCOME' AND branch_id IS NULL AND balance >= 0))
    AND (account_code <> 'REWARDS_EXPENSE' OR (account_type = 'EXPENSE' AND branch_id IS NULL AND balance >= 0))
    AND (account_code <> 'REWARDS_LIABILITY' OR (account_type = 'LIABILITY' AND branch_id IS NULL AND balance >= 0))
);

INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at)
SELECT gen_random_uuid(), code, label, type, 'ACTIVE', 0, statement_timestamp(), statement_timestamp()
FROM (VALUES
    ('CREDIT_CARD_REPAYMENT_BACKING', 'Credit-Card Repayment Backing', 'ASSET'),
    ('INTEREST_INCOME', 'Interest Income', 'INCOME'),
    ('REWARDS_EXPENSE', 'Rewards Expense', 'EXPENSE'),
    ('REWARDS_LIABILITY', 'Rewards Liability', 'LIABILITY')
) AS positions(code, label, type);

ALTER TABLE financial_transaction
    DROP CONSTRAINT chk_financial_transaction_type,
    DROP CONSTRAINT chk_credit_card_purchase_fields,
    ADD COLUMN credit_card_payment_source_id UUID,
    ADD COLUMN credit_card_debt_reduction credit_card_money,
    ADD COLUMN credit_card_late_fee credit_card_money,
    ADD CONSTRAINT uk_financial_credit_event_owner UNIQUE (id, credit_card_id),
    ADD CONSTRAINT fk_financial_credit_payment_source_owner FOREIGN KEY (credit_card_payment_source_id, credit_card_customer_id)
        REFERENCES account (id, customer_id),
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT',
            'CREDIT_CARD_REWARD_EARN', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY')
    ),
    ADD CONSTRAINT chk_financial_credit_card_fields CHECK (
        (transaction_type LIKE 'CREDIT_CARD_%') = (credit_card_id IS NOT NULL)
        AND (credit_card_id IS NULL) = (credit_card_customer_id IS NULL)
        AND (credit_card_id IS NOT NULL OR credit_card_billing_cycle_id IS NULL)
        AND (transaction_type = 'CREDIT_CARD_PAYMENT') = (credit_card_payment_source_id IS NOT NULL)
        AND (transaction_type = 'CREDIT_CARD_REWARD_REDEEM') = (credit_card_debt_reduction IS NOT NULL)
        AND (credit_card_debt_reduction IS NULL OR credit_card_debt_reduction <= amount)
        AND (transaction_type = 'CREDIT_CARD_ASSESSMENT') = (credit_card_late_fee IS NOT NULL)
        AND (credit_card_late_fee IS NULL OR credit_card_late_fee <= amount)
        AND (transaction_type = 'CREDIT_CARD_PURCHASE') = (credit_balance_applied_amount IS NOT NULL)
        AND (transaction_type <> 'CREDIT_CARD_PURCHASE' OR (
            payment_method IS NOT NULL AND payment_method = 'CREDIT_CARD'
            AND credit_card_billing_cycle_id IS NOT NULL AND credit_balance_applied_amount <= amount + fee_amount
            AND (status = 'SUCCESS' OR credit_balance_applied_amount = 0 AND failure_reason IS NOT NULL)
        ))
        AND (transaction_type <> 'CREDIT_CARD_PAYMENT' OR (payment_method IS NOT NULL
            AND payment_method IN ('CREDIT_CARD_MANUAL_PAYMENT', 'CREDIT_CARD_AUTOMATIC_PAYMENT')))
        AND (transaction_type <> 'CREDIT_CARD_ASSESSMENT' OR credit_card_billing_cycle_id IS NOT NULL)
        AND (transaction_type NOT IN ('CREDIT_CARD_ASSESSMENT', 'CREDIT_CARD_REWARD_EARN',
            'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY') OR status = 'SUCCESS')
    );

CREATE INDEX ix_financial_credit_card_payments ON financial_transaction (credit_card_id, transaction_at DESC, id DESC)
    WHERE transaction_type = 'CREDIT_CARD_PAYMENT';

CREATE TABLE credit_card_cycle_payment_allocation (
    id UUID PRIMARY KEY,
    financial_transaction_id UUID NOT NULL,
    credit_card_id UUID NOT NULL,
    credit_card_billing_cycle_id UUID NOT NULL,
    principal_amount credit_card_money NOT NULL,
    charge_amount credit_card_money NOT NULL,
    allocated_at TIMESTAMPTZ NOT NULL CHECK (isfinite(allocated_at)),
    UNIQUE (financial_transaction_id, credit_card_billing_cycle_id),
    FOREIGN KEY (financial_transaction_id, credit_card_id) REFERENCES financial_transaction (id, credit_card_id),
    FOREIGN KEY (credit_card_billing_cycle_id, credit_card_id) REFERENCES credit_card_billing_cycle (id, credit_card_id),
    CHECK (principal_amount + charge_amount > 0)
);
CREATE INDEX ix_credit_card_cycle_allocations ON credit_card_cycle_payment_allocation (credit_card_billing_cycle_id, allocated_at);

CREATE TABLE credit_card_reward (
    id UUID PRIMARY KEY,
    credit_card_id UUID NOT NULL REFERENCES credit_card (id),
    financial_transaction_id UUID NOT NULL UNIQUE,
    purchase_transaction_id UUID UNIQUE,
    event_type VARCHAR(16) NOT NULL CHECK (event_type IN ('EARN', 'REDEEM', 'EXPIRE')),
    points BIGINT NOT NULL CHECK (points > 0),
    value credit_card_money NOT NULL CHECK (value > 0),
    earned_inr_per_point credit_card_money CHECK (earned_inr_per_point > 0),
    earned_points_per_rupee NUMERIC CHECK (earned_points_per_rupee > 0 AND earned_points_per_rupee <= 99999999999999999.99),
    expires_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    UNIQUE (id, credit_card_id),
    FOREIGN KEY (financial_transaction_id, credit_card_id) REFERENCES financial_transaction (id, credit_card_id),
    FOREIGN KEY (purchase_transaction_id, credit_card_id) REFERENCES financial_transaction (id, credit_card_id),
    CHECK ((event_type = 'EARN' AND purchase_transaction_id IS NOT NULL AND earned_inr_per_point IS NOT NULL
        AND earned_points_per_rupee IS NOT NULL AND expires_at IS NOT NULL AND expires_at > created_at AND isfinite(expires_at)
        AND value = points * earned_inr_per_point)
        OR (event_type <> 'EARN' AND purchase_transaction_id IS NULL AND earned_inr_per_point IS NULL
            AND earned_points_per_rupee IS NULL AND expires_at IS NULL))
);
CREATE INDEX ix_credit_card_reward_history ON credit_card_reward (credit_card_id, created_at DESC, id DESC);

CREATE TABLE credit_card_reward_lot (
    id UUID PRIMARY KEY,
    credit_card_id UUID NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL CHECK (isfinite(expires_at)),
    remaining_points BIGINT NOT NULL CHECK (remaining_points >= 0),
    UNIQUE (id, credit_card_id),
    FOREIGN KEY (id, credit_card_id) REFERENCES credit_card_reward (id, credit_card_id)
);
CREATE INDEX ix_credit_reward_lot_eligible ON credit_card_reward_lot (credit_card_id, expires_at, id)
    WHERE remaining_points > 0;
CREATE INDEX ix_credit_reward_lot_expiry ON credit_card_reward_lot (expires_at, id)
    WHERE remaining_points > 0;

CREATE TABLE credit_card_reward_consumption (
    id UUID PRIMARY KEY,
    reward_event_id UUID NOT NULL,
    reward_lot_id UUID NOT NULL,
    credit_card_id UUID NOT NULL,
    points BIGINT NOT NULL CHECK (points > 0),
    UNIQUE (reward_event_id, reward_lot_id),
    FOREIGN KEY (reward_event_id, credit_card_id) REFERENCES credit_card_reward (id, credit_card_id),
    FOREIGN KEY (reward_lot_id, credit_card_id) REFERENCES credit_card_reward_lot (id, credit_card_id)
);
CREATE INDEX ix_credit_reward_consumption_lot ON credit_card_reward_consumption (reward_lot_id);

CREATE TRIGGER guard_credit_card_allocation_recording BEFORE INSERT ON credit_card_cycle_payment_allocation
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER guard_credit_card_reward_recording BEFORE INSERT ON credit_card_reward
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER immutable_credit_card_allocation BEFORE UPDATE OR DELETE ON credit_card_cycle_payment_allocation
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_credit_card_allocation BEFORE TRUNCATE ON credit_card_cycle_payment_allocation
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER immutable_credit_card_reward BEFORE UPDATE OR DELETE ON credit_card_reward
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_credit_card_reward BEFORE TRUNCATE ON credit_card_reward
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER immutable_credit_card_reward_consumption BEFORE UPDATE OR DELETE ON credit_card_reward_consumption
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_credit_card_reward_consumption BEFORE TRUNCATE ON credit_card_reward_consumption
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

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
        'CUSTOMER_CREDIT_CARD_LIMIT', 'CUSTOMER_CREDIT_CARD_AUTOPAY', 'CUSTOMER_CREDIT_CARD_REPAYMENT')
);

CREATE OR REPLACE FUNCTION guard_transaction_account_effect_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT')) THEN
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
            OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT')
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
        AND transaction_type IN ('CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT', 'CREDIT_CARD_REWARD_REDEEM');
    IF NOT FOUND OR OLD.balance_change_transaction_id = pg_current_xact_id() THEN
        RAISE EXCEPTION 'Credit card financial balance change requires a matching event' USING ERRCODE = '23514';
    END IF;
    outstanding_delta := CASE event.transaction_type
        WHEN 'CREDIT_CARD_PURCHASE' THEN event.amount + event.fee_amount - event.credit_balance_applied_amount
        WHEN 'CREDIT_CARD_PAYMENT' THEN -event.amount
        WHEN 'CREDIT_CARD_ASSESSMENT' THEN event.amount
        WHEN 'CREDIT_CARD_REWARD_REDEEM' THEN -event.credit_card_debt_reduction END;
    credit_delta := CASE event.transaction_type
        WHEN 'CREDIT_CARD_PURCHASE' THEN -event.credit_balance_applied_amount
        WHEN 'CREDIT_CARD_REWARD_REDEEM' THEN event.amount - event.credit_card_debt_reduction ELSE 0 END;
    IF NEW.outstanding_amount - OLD.outstanding_amount <> outstanding_delta
        OR NEW.credit_balance - OLD.credit_balance <> credit_delta THEN
        RAISE EXCEPTION 'Credit card balances do not reconcile to the event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION validate_credit_card_purchase_ledger_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    net NUMERIC;
BEGIN
    IF EXISTS (SELECT 1 FROM financial_transaction WHERE transaction_type LIKE 'CREDIT_CARD_%'
                AND recording_transaction_id = pg_current_xact_id()) THEN
        SELECT coalesce(sum(CASE WHEN (NEW.account_type IN ('ASSET', 'EXPENSE')) = (e.entry_type = 'DEBIT')
            THEN e.amount ELSE -e.amount END), 0)
        INTO net FROM ledger_entry e JOIN financial_transaction f ON f.id = e.financial_transaction_id
            WHERE f.recording_transaction_id = pg_current_xact_id() AND e.ledger_account_id = NEW.id;
        IF OLD.balance_change_transaction_id = pg_current_xact_id() OR NEW.balance - OLD.balance <> net THEN
            RAISE EXCEPTION 'Credit card ledger change requires matching entries' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION validate_credit_card_activity() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
        SELECT 1 FROM credit_card_billing_cycle WHERE id = NEW.credit_card_billing_cycle_id
            AND status = 'OPEN' AND collectible_change_transaction_id = NEW.recording_transaction_id
    ) THEN
        RAISE EXCEPTION 'A credit card assessment requires current cycle charges' USING ERRCODE = '23514';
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
    IF EXISTS (
        WITH expected(code, side, amount) AS (
            SELECT debit_a, 'DEBIT', NEW.amount
            UNION ALL SELECT debit_b, 'DEBIT', NEW.amount WHERE debit_b IS NOT NULL
            UNION ALL SELECT credit_a, 'CREDIT', part_a WHERE part_a > 0
            UNION ALL SELECT credit_b, 'CREDIT', part_b WHERE part_b > 0
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id = NEW.id AND a.status = 'ACTIVE'
                AND a.balance_change_transaction_id = NEW.recording_transaction_id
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

CREATE CONSTRAINT TRIGGER validate_credit_card_activity_event
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.transaction_type IN ('CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT', 'CREDIT_CARD_REWARD_EARN',
            'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY'))
    EXECUTE FUNCTION validate_credit_card_activity();

CREATE FUNCTION guard_credit_card_assessment_history() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.minimum_due_percentage IS DISTINCT FROM OLD.minimum_due_percentage
        OR OLD.automatic_payment_attempted_at IS NOT NULL AND
            (NEW.automatic_payment_attempted_at, NEW.automatic_payment_outcome) IS DISTINCT FROM
            (OLD.automatic_payment_attempted_at, OLD.automatic_payment_outcome)
        OR OLD.assessed_at IS NOT NULL AND
            (NEW.assessed_at, NEW.minimum_due_missed, NEW.paid_at_cutoff, NEW.principal_at_cutoff,
                NEW.applied_interest_rate, NEW.configured_late_fee, NEW.assessed_interest, NEW.assessed_late_fee)
            IS DISTINCT FROM
            (OLD.assessed_at, OLD.minimum_due_missed, OLD.paid_at_cutoff, OLD.principal_at_cutoff,
                OLD.applied_interest_rate, OLD.configured_late_fee, OLD.assessed_interest, OLD.assessed_late_fee) THEN
        RAISE EXCEPTION 'Credit card assessments and completed attempts are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER immutable_credit_card_assessment
    BEFORE UPDATE ON credit_card_billing_cycle FOR EACH ROW EXECUTE FUNCTION guard_credit_card_assessment_history();

CREATE FUNCTION validate_credit_reward_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    event financial_transaction%ROWTYPE;
    points_total NUMERIC;
    value_total NUMERIC;
BEGIN
    SELECT * INTO STRICT event FROM financial_transaction WHERE id = NEW.financial_transaction_id;
    IF event.status <> 'SUCCESS' OR event.amount <> NEW.value OR event.transaction_at <> NEW.created_at THEN
        RAISE EXCEPTION 'Reward record must match its financial event' USING ERRCODE = '23514';
    END IF;
    IF NEW.event_type = 'EARN' THEN
        IF event.transaction_type <> 'CREDIT_CARD_REWARD_EARN'
            OR NOT EXISTS (SELECT 1 FROM financial_transaction WHERE id = NEW.purchase_transaction_id
                AND status = 'SUCCESS' AND transaction_type = 'CREDIT_CARD_PURCHASE'
                AND recording_transaction_id = event.recording_transaction_id
                AND trunc(amount * NEW.earned_points_per_rupee) = NEW.points)
            OR NOT EXISTS (SELECT 1 FROM credit_card_reward_lot WHERE id = NEW.id
                AND remaining_points = NEW.points AND expires_at = NEW.expires_at)
        THEN
            RAISE EXCEPTION 'Reward earning must match a successful purchase and earning lot' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF (NEW.event_type = 'REDEEM' AND event.transaction_type <> 'CREDIT_CARD_REWARD_REDEEM')
            OR (NEW.event_type = 'EXPIRE' AND event.transaction_type <> 'CREDIT_CARD_REWARD_EXPIRY')
        THEN
            RAISE EXCEPTION 'Invalid reward consumption event type' USING ERRCODE = '23514';
        END IF;
        SELECT coalesce(sum(c.points), 0), coalesce(sum(c.points * r.earned_inr_per_point), 0)
        INTO points_total, value_total FROM credit_card_reward_consumption c
        JOIN credit_card_reward r ON r.id = c.reward_lot_id
        WHERE c.reward_event_id = NEW.id
            AND (NEW.event_type = 'REDEEM' AND NEW.created_at < r.expires_at
                 OR NEW.event_type = 'EXPIRE' AND NEW.created_at >= r.expires_at);
        IF points_total <> NEW.points OR value_total <> NEW.value OR EXISTS (
            SELECT 1 FROM credit_card_reward_consumption c JOIN credit_card_reward_lot l ON l.id = c.reward_lot_id
            JOIN credit_card_reward earned ON earned.id = l.id
            WHERE c.reward_event_id = NEW.id AND l.remaining_points <> earned.points - (
                SELECT coalesce(sum(points), 0) FROM credit_card_reward_consumption WHERE reward_lot_id = l.id
            )
        ) THEN
            RAISE EXCEPTION 'Reward lot consumption does not reconcile' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_credit_reward_event_recording
    AFTER INSERT ON credit_card_reward DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_credit_reward_event();

CREATE FUNCTION guard_credit_reward_consumption_insert() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM credit_card_reward r JOIN financial_transaction f ON f.id = r.financial_transaction_id
        WHERE r.id = NEW.reward_event_id AND r.event_type IN ('REDEEM', 'EXPIRE')
        AND f.recording_transaction_id = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'Reward consumption must be recorded with its financial event' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_credit_reward_consumption_recording BEFORE INSERT ON credit_card_reward_consumption
    FOR EACH ROW EXECUTE FUNCTION guard_credit_reward_consumption_insert();

CREATE FUNCTION validate_credit_reward_lot() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    original BIGINT;
    consumed NUMERIC;
BEGIN
    SELECT points INTO STRICT original FROM credit_card_reward WHERE id = NEW.id AND event_type = 'EARN'
        AND credit_card_id = NEW.credit_card_id AND expires_at = NEW.expires_at;
    SELECT coalesce(sum(points), 0) INTO consumed FROM credit_card_reward_consumption WHERE reward_lot_id = NEW.id;
    IF NEW.remaining_points <> original - consumed THEN
        RAISE EXCEPTION 'Reward lot remaining points do not reconcile' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_credit_reward_lot_balance
    AFTER INSERT OR UPDATE ON credit_card_reward_lot DEFERRABLE INITIALLY DEFERRED
    FOR EACH ROW EXECUTE FUNCTION validate_credit_reward_lot();
CREATE TRIGGER permanent_credit_reward_lot BEFORE DELETE ON credit_card_reward_lot
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER prevent_credit_reward_lot_truncate BEFORE TRUNCATE ON credit_card_reward_lot
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION mark_credit_collectible_change() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.remaining_charges <> 0 OR NEW.paid_amount <> 0 THEN
            RAISE EXCEPTION 'New cycles must have zero charges and payments' USING ERRCODE = '23514';
        END IF;
        NEW.collectible_change_transaction_id := NULL;
    ELSIF (NEW.remaining_principal, NEW.remaining_charges, NEW.paid_amount)
        IS DISTINCT FROM (OLD.remaining_principal, OLD.remaining_charges, OLD.paid_amount) THEN
        NEW.collectible_change_transaction_id := pg_current_xact_id();
    ELSE
        NEW.collectible_change_transaction_id := OLD.collectible_change_transaction_id;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER mark_credit_card_collectible_balance BEFORE INSERT OR UPDATE ON credit_card_billing_cycle
    FOR EACH ROW EXECUTE FUNCTION mark_credit_collectible_change();

CREATE FUNCTION validate_credit_card_cycle_balance() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    principal_delta NUMERIC;
    charges_delta NUMERIC;
    paid_delta NUMERIC;
BEGIN
    SELECT coalesce(sum(CASE WHEN f.transaction_type = 'CREDIT_CARD_PURCHASE'
        THEN f.amount + f.fee_amount - f.credit_balance_applied_amount ELSE 0 END), 0),
        coalesce(sum(CASE WHEN f.transaction_type = 'CREDIT_CARD_ASSESSMENT' THEN f.amount ELSE 0 END), 0)
    INTO principal_delta, charges_delta FROM financial_transaction f
    WHERE f.recording_transaction_id = pg_current_xact_id() AND f.status = 'SUCCESS'
        AND f.credit_card_billing_cycle_id = NEW.id;
    SELECT principal_delta - coalesce(sum(a.principal_amount), 0), charges_delta - coalesce(sum(a.charge_amount), 0),
        CASE WHEN NEW.billed_at IS NULL THEN 0 ELSE coalesce(sum(a.principal_amount + a.charge_amount), 0) END
    INTO principal_delta, charges_delta, paid_delta FROM credit_card_cycle_payment_allocation a
    JOIN financial_transaction f ON f.id = a.financial_transaction_id
    WHERE f.recording_transaction_id = pg_current_xact_id() AND a.credit_card_billing_cycle_id = NEW.id;
    IF NEW.remaining_principal - OLD.remaining_principal <> principal_delta OR
        NEW.remaining_charges - OLD.remaining_charges <> charges_delta OR NEW.paid_amount - OLD.paid_amount <> paid_delta
        OR OLD.collectible_change_transaction_id = pg_current_xact_id() THEN
        RAISE EXCEPTION 'Credit card cycle balances do not reconcile to the journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_credit_card_cycle_balance_change
    AFTER UPDATE ON credit_card_billing_cycle DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN ((OLD.remaining_principal, OLD.remaining_charges, OLD.paid_amount)
       IS DISTINCT FROM (NEW.remaining_principal, NEW.remaining_charges, NEW.paid_amount))
    EXECUTE FUNCTION validate_credit_card_cycle_balance();

CREATE FUNCTION guard_credit_card_allocation_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM financial_transaction f JOIN credit_card_billing_cycle c
        ON c.id = NEW.credit_card_billing_cycle_id
        WHERE f.id = NEW.financial_transaction_id AND f.status = 'SUCCESS' AND f.transaction_at = NEW.allocated_at
        AND (f.transaction_type = 'CREDIT_CARD_REWARD_REDEEM'
            OR f.transaction_type = 'CREDIT_CARD_PAYMENT' AND c.billed_at IS NOT NULL
                AND (f.credit_card_billing_cycle_id IS NULL OR f.credit_card_billing_cycle_id = c.id))) THEN
        RAISE EXCEPTION 'The event cannot reduce this billing cycle' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_credit_card_allocation_type BEFORE INSERT ON credit_card_cycle_payment_allocation
    FOR EACH ROW EXECUTE FUNCTION guard_credit_card_allocation_event();

CREATE FUNCTION validate_credit_card_reward_financial_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM credit_card_reward WHERE financial_transaction_id = NEW.id) THEN
        RAISE EXCEPTION 'Reward financial events require a permanent reward record' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_credit_card_reward_financial_recording
    AFTER INSERT ON financial_transaction DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (NEW.transaction_type IN ('CREDIT_CARD_REWARD_EARN', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY'))
    EXECUTE FUNCTION validate_credit_card_reward_financial_event();
