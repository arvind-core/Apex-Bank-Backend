ALTER TABLE financial_transaction
    DROP CONSTRAINT chk_financial_transaction_type,
    DROP CONSTRAINT chk_financial_transaction_fee_amount,
    ADD COLUMN originated_loan_id UUID UNIQUE,
    ADD CONSTRAINT chk_financial_transaction_type CHECK (
        transaction_type IN ('CENTRAL_FUND_INJECTION', 'BRANCH_INITIAL_FUNDING', 'ACCOUNT_INITIAL_FUNDING',
            'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_ASSESSMENT',
            'CREDIT_CARD_REWARD_EARN', 'CREDIT_CARD_REWARD_REDEEM', 'CREDIT_CARD_REWARD_EXPIRY',
            'CREDIT_CARD_CREDIT_SETTLEMENT', 'LOAN_DISBURSEMENT')),
    ADD CONSTRAINT chk_financial_transaction_fee_amount CHECK (
        fee_amount BETWEEN 0 AND 99999999999999999.99 AND fee_amount = trunc(fee_amount, 2)
        AND (transaction_type IN ('ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'LOAN_DISBURSEMENT')
            AND status = 'SUCCESS' OR fee_amount = 0)),
    ADD CONSTRAINT chk_loan_disbursement_event CHECK (
        (transaction_type = 'LOAN_DISBURSEMENT') = (originated_loan_id IS NOT NULL)
        AND (originated_loan_id IS NULL OR (status = 'SUCCESS' AND amount > fee_amount AND payment_method IS NULL)));

CREATE TABLE loan_origination (
    loan_id UUID PRIMARY KEY,
    application_id UUID NOT NULL UNIQUE REFERENCES loan_application(id),
    financial_transaction_id UUID NOT NULL UNIQUE REFERENCES financial_transaction(id),
    customer_id UUID NOT NULL REFERENCES customer(id),
    lending_branch_id UUID NOT NULL REFERENCES branch(id),
    destination_account_id UUID NOT NULL,
    FOREIGN KEY (destination_account_id, customer_id) REFERENCES account(id, customer_id)
);
ALTER TABLE financial_transaction ADD CONSTRAINT fk_financial_originated_loan
    FOREIGN KEY (originated_loan_id) REFERENCES loan_origination(loan_id) DEFERRABLE INITIALLY DEFERRED;
CREATE UNIQUE INDEX uk_loan_disbursement_posting_transaction ON financial_transaction(recording_transaction_id)
    WHERE transaction_type = 'LOAN_DISBURSEMENT';
CREATE FUNCTION guard_loan_origination_event() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM financial_transaction WHERE id = NEW.financial_transaction_id
        AND recording_transaction_id = pg_current_xact_id()
        AND originated_loan_id = NEW.loan_id AND transaction_type = 'LOAN_DISBURSEMENT' AND status = 'SUCCESS') THEN
        RAISE EXCEPTION 'A loan origination requires its same-transaction disbursement' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER loan_origination_event_in_same_transaction BEFORE INSERT ON loan_origination
    FOR EACH ROW EXECUTE FUNCTION guard_loan_origination_event();
CREATE TRIGGER immutable_loan_origination BEFORE UPDATE OR DELETE ON loan_origination
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_loan_origination BEFORE TRUNCATE ON loan_origination
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

ALTER TABLE ledger_account ADD CONSTRAINT chk_loan_ledger_accounts CHECK (
    account_code NOT IN ('LOAN_RECEIVABLES', 'LOAN_FEE_BACKING')
    OR (account_type = 'ASSET' AND branch_id IS NULL AND balance >= 0));
INSERT INTO ledger_account (id, account_code, account_name, account_type, status, balance, created_at, updated_at)
VALUES (gen_random_uuid(), 'LOAN_RECEIVABLES', 'Loan Receivables', 'ASSET', 'ACTIVE', 0, now(), now()),
       (gen_random_uuid(), 'LOAN_FEE_BACKING', 'Loan Processing Fee Backing', 'ASSET', 'ACTIVE', 0, now(), now());

ALTER TABLE loan_origination ADD CONSTRAINT uk_origination_application_loan UNIQUE (loan_id, application_id);
ALTER TABLE loan_application
    DROP CONSTRAINT loan_application_status_check,
    DROP CONSTRAINT chk_loan_review_shape,
    DROP CONSTRAINT chk_loan_offer_shape,
    ADD COLUMN loan_id UUID,
    ADD CONSTRAINT loan_application_status_check CHECK (status IN (
        'PENDING_REVIEW', 'CANCELLED', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS', 'REJECTED', 'DECLINED', 'DISBURSED')),
    ADD CONSTRAINT chk_loan_review_shape CHECK (
        (manager_decision IS NULL AND reviewing_manager_id IS NULL AND reviewed_at IS NULL AND review_reason IS NULL
            AND status NOT IN ('REJECTED', 'DECLINED', 'DISBURSED'))
        OR (manager_decision IS NOT NULL AND reviewing_manager_id IS NOT NULL AND reviewed_at IS NOT NULL
            AND reviewed_at >= created_at AND reviewed_at < valid_till AND reviewed_at <= updated_at
            AND ((manager_decision = 'REJECT' AND status = 'REJECTED' AND review_reason ~ '[^[:space:]]')
                OR (manager_decision = 'APPROVE' AND status = 'DISBURSED' AND approved_amount = requested_amount)
                OR (manager_decision = 'APPROVE_WITH_DIFFERENT_AMOUNT'
                    AND status IN ('OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS', 'DECLINED', 'DISBURSED')))) IS TRUE),
    ADD CONSTRAINT chk_loan_offer_shape CHECK (
        (offer_id IS NULL AND offer_validity_policy_version IS NULL AND offer_valid_till IS NULL
            AND ((manager_decision = 'APPROVE' AND approved_amount = requested_amount)
                OR (manager_decision IS DISTINCT FROM 'APPROVE' AND approved_amount IS NULL)) AND offer_responded_at IS NULL
            AND manager_decision IS DISTINCT FROM 'APPROVE_WITH_DIFFERENT_AMOUNT')
        OR (offer_id IS NOT NULL AND manager_decision = 'APPROVE_WITH_DIFFERENT_AMOUNT'
            AND offer_validity_policy_version IS NOT NULL AND offer_valid_till > reviewed_at AND isfinite(offer_valid_till)
            AND approved_amount BETWEEN 1 AND 10000000 AND approved_amount <> requested_amount
            AND ((status = 'OFFER_PENDING' AND offer_responded_at IS NULL)
                OR (status IN ('ACCEPTED_AWAITING_FUNDS', 'DECLINED', 'DISBURSED') AND offer_responded_at BETWEEN reviewed_at AND updated_at
                    AND offer_responded_at < offer_valid_till))) IS TRUE),
    ADD CONSTRAINT chk_loan_application_origination CHECK ((status = 'DISBURSED') = (loan_id IS NOT NULL)),
    ADD CONSTRAINT fk_application_origination FOREIGN KEY (loan_id, id) REFERENCES loan_origination(loan_id, application_id)
        DEFERRABLE INITIALLY DEFERRED;

CREATE OR REPLACE FUNCTION guard_loan_application() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    submitted_terms JSONB;
    validity JSONB;
    offer_validity JSONB;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT terms INTO STRICT submitted_terms FROM loan_product_version
        WHERE product_id = NEW.loan_product_id AND version = NEW.product_version;
        SELECT value INTO validity FROM configuration_history
        WHERE version = NEW.validity_policy_version AND setting_key = 'loanValidityPolicy';
        IF NEW.status <> 'PENDING_REVIEW' OR NEW.manager_decision IS NOT NULL OR validity IS NULL
            OR (submitted_terms->>'active')::boolean IS DISTINCT FROM true
            OR NEW.requested_amount NOT BETWEEN (submitted_terms->>'minimum_amount')::numeric
                AND (submitted_terms->>'maximum_amount')::numeric
            OR NEW.requested_tenure_months NOT BETWEEN (submitted_terms->>'minimum_tenure_months')::integer
                AND (submitted_terms->>'maximum_tenure_months')::integer
            OR NEW.submitted_age NOT BETWEEN (submitted_terms->>'minimum_age')::integer
                AND (submitted_terms->>'maximum_age')::integer
            OR NEW.submitted_trust_score < (submitted_terms->>'minimum_trust_score')::integer
            OR NEW.valid_till - NEW.created_at <> make_interval(hours => 24 * (validity->>'applicationValidityDays')::integer) THEN
            RAISE EXCEPTION 'Loan application does not match its submitted policies' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF (NEW.id, NEW.customer_id, NEW.loan_product_id, NEW.product_version, NEW.validity_policy_version,
                NEW.requested_amount, NEW.requested_tenure_months, NEW.submitted_age, NEW.submitted_trust_score, NEW.created_at)
            IS DISTINCT FROM (OLD.id, OLD.customer_id, OLD.loan_product_id, OLD.product_version, OLD.validity_policy_version,
                OLD.requested_amount, OLD.requested_tenure_months, OLD.submitted_age, OLD.submitted_trust_score, OLD.created_at)
            OR NEW.updated_at < OLD.updated_at
            OR (OLD.status IN ('CANCELLED', 'REJECTED', 'DECLINED', 'DISBURSED') AND NEW IS DISTINCT FROM OLD)
            OR (NEW.status <> OLD.status AND NOT (
                (OLD.status = 'PENDING_REVIEW' AND NEW.status IN ('OFFER_PENDING', 'CANCELLED', 'REJECTED', 'DISBURSED'))
                OR (OLD.status = 'OFFER_PENDING' AND NEW.status IN ('ACCEPTED_AWAITING_FUNDS', 'DECLINED'))
                OR (OLD.status = 'ACCEPTED_AWAITING_FUNDS' AND NEW.status = 'DISBURSED')))
            OR (OLD.status = 'ACCEPTED_AWAITING_FUNDS' AND NEW.status <> 'DISBURSED' AND NEW IS DISTINCT FROM OLD)
            OR (NEW.status <> OLD.status AND NEW.updated_at >= COALESCE(OLD.offer_valid_till, OLD.valid_till))
            OR (OLD.manager_decision IS NOT NULL AND
                (NEW.manager_decision, NEW.reviewing_manager_id, NEW.review_reason, NEW.reviewed_at,
                 NEW.offer_id, NEW.offer_validity_policy_version, NEW.offer_valid_till, NEW.approved_amount, NEW.branch_id)
                IS DISTINCT FROM
                (OLD.manager_decision, OLD.reviewing_manager_id, OLD.review_reason, OLD.reviewed_at,
                 OLD.offer_id, OLD.offer_validity_policy_version, OLD.offer_valid_till, OLD.approved_amount, OLD.branch_id))
            OR (NEW.status <> OLD.status AND NEW.status IN ('ACCEPTED_AWAITING_FUNDS', 'DECLINED')
                AND (OLD.offer_id IS NULL OR NEW.offer_responded_at IS DISTINCT FROM NEW.updated_at))
            OR (NEW.status = OLD.status AND
                (NEW.manager_decision, NEW.offer_responded_at) IS DISTINCT FROM (OLD.manager_decision, OLD.offer_responded_at))
            OR (NEW.status = 'CANCELLED' AND (OLD.status <> 'PENDING_REVIEW' OR NEW.updated_at >= OLD.valid_till))
            OR NEW.valid_till <> OLD.valid_till
            OR (NEW.destination_revision <> OLD.destination_revision AND NEW.destination_revision <> OLD.destination_revision + 1)
            OR ((NEW.disbursement_account_id, NEW.mandate_verified_at) IS DISTINCT FROM
                (OLD.disbursement_account_id, OLD.mandate_verified_at) AND NEW.destination_revision = OLD.destination_revision) THEN
            RAISE EXCEPTION 'Loan application terms or state transition are invalid' USING ERRCODE = '23514';
        END IF;
    END IF;
    IF TG_OP = 'UPDATE' AND OLD.status = 'PENDING_REVIEW' AND NEW.status IN ('OFFER_PENDING', 'REJECTED', 'DISBURSED') THEN
        IF NEW.reviewed_at IS DISTINCT FROM NEW.updated_at
            OR (NEW.status = 'DISBURSED' AND NEW.manager_decision IS DISTINCT FROM 'APPROVE')
            OR (NEW.status = 'REJECTED' AND NEW.manager_decision IS DISTINCT FROM 'REJECT')
            OR (NEW.status = 'OFFER_PENDING' AND NEW.manager_decision IS DISTINCT FROM 'APPROVE_WITH_DIFFERENT_AMOUNT') THEN
            RAISE EXCEPTION 'Loan review evidence is required' USING ERRCODE = '23514';
        END IF;
        IF NEW.status = 'OFFER_PENDING' THEN
            SELECT terms INTO STRICT submitted_terms FROM loan_product_version
            WHERE product_id = NEW.loan_product_id AND version = NEW.product_version;
            SELECT value INTO offer_validity FROM configuration_history
            WHERE version = NEW.offer_validity_policy_version AND setting_key = 'loanValidityPolicy';
            IF offer_validity IS NULL OR NEW.disbursement_account_id IS NULL
                OR NEW.offer_valid_till - NEW.reviewed_at <> make_interval(hours => 24 * (offer_validity->>'revisedOfferValidityDays')::integer)
                OR NEW.approved_amount NOT BETWEEN (submitted_terms->>'minimum_amount')::numeric
                    AND (submitted_terms->>'maximum_amount')::numeric THEN
                RAISE EXCEPTION 'Loan offer does not match its frozen terms or validity policy' USING ERRCODE = '23514';
            END IF;
        END IF;
    END IF;
    IF NEW.disbursement_account_id IS NOT NULL
        AND (TG_OP = 'INSERT' OR (NEW.destination_revision, NEW.branch_id) IS DISTINCT FROM (OLD.destination_revision, OLD.branch_id))
        AND NOT EXISTS (SELECT 1 FROM account WHERE id = NEW.disbursement_account_id
                        AND customer_id = NEW.customer_id AND branch_id = NEW.branch_id AND status = 'ACTIVE') THEN
        RAISE EXCEPTION 'Loan destination must be an active owned account in the review branch' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_transaction_account_effect_event() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM financial_transaction WHERE id = NEW.financial_transaction_id AND status = 'SUCCESS'
        AND transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT', 'LOAN_DISBURSEMENT')) THEN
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
            OR transaction_type = 'LOAN_DISBURSEMENT'
            OR (transaction_type IN ('ACCOUNT_INITIAL_FUNDING', 'ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'CREDIT_CARD_CREDIT_SETTLEMENT')
                AND NEW.position_type = 'CUSTOMER_DEPOSIT_POSITION'))) THEN
        RAISE EXCEPTION 'Financial event cannot move a branch position' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION validate_loan_disbursement() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    origination loan_origination%ROWTYPE;
    application loan_application%ROWTYPE;
    destination account%ROWTYPE;
    funds_code TEXT;
    backing_code TEXT;
    liability_code TEXT;
    branch_name TEXT;
    fee_rate NUMERIC;
    net NUMERIC := NEW.amount - NEW.fee_amount;
BEGIN
    SELECT * INTO STRICT origination FROM loan_origination WHERE financial_transaction_id = NEW.id;
    SELECT * INTO STRICT application FROM loan_application WHERE id = origination.application_id;
    SELECT * INTO STRICT destination FROM account WHERE id = origination.destination_account_id;
    SELECT name INTO branch_name FROM branch WHERE id = origination.lending_branch_id AND status = 'ACTIVE';
    SELECT (terms->>'processing_fee_rate')::numeric INTO fee_rate FROM loan_product_version
        WHERE product_id = application.loan_product_id AND version = application.product_version;
    funds_code := 'BRANCH_FUNDS:' || origination.lending_branch_id;
    backing_code := 'CUSTOMER_DEPOSIT_BACKING:' || destination.branch_id;
    liability_code := 'CUSTOMER_DEPOSIT_LIABILITY:' || destination.branch_id;
    IF origination.loan_id <> NEW.originated_loan_id
        OR (application.customer_id, application.branch_id, application.disbursement_account_id)
            IS DISTINCT FROM (origination.customer_id, origination.lending_branch_id, destination.id)
        OR application.status <> 'DISBURSED' OR application.loan_id IS DISTINCT FROM origination.loan_id
        OR NEW.transaction_at >= coalesce(application.offer_valid_till, application.valid_till)
        OR application.mandate_verified_at IS NULL OR branch_name IS NULL OR destination.status <> 'ACTIVE'
        OR destination.branch_id <> origination.lending_branch_id
        OR NEW.amount <> coalesce(application.approved_amount, application.requested_amount)
        OR NEW.fee_amount IS DISTINCT FROM round(NEW.amount * fee_rate / 100, 2)
        OR destination.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR EXISTS (SELECT FROM account_closure_request WHERE account_id = destination.id
            AND status = 'PENDING' AND valid_till > NEW.transaction_at)
        OR EXISTS (SELECT FROM central_ledger_movement WHERE financial_transaction_id = NEW.id)
        OR (SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (SELECT FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
            AND account_id = destination.id AND direction = 'CREDIT' AND amount = net AND resulting_balance = destination.balance)
        OR (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 2
        OR NOT EXISTS (SELECT FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            JOIN ledger_account a ON a.id = p.funding_account_id
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = origination.lending_branch_id
                AND m.position_type = 'BRANCH_FUNDS' AND m.direction = 'DECREASE' AND m.amount = NEW.amount
                AND m.resulting_position = a.balance AND a.account_code = funds_code)
        OR NOT EXISTS (SELECT FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = destination.branch_id
                AND m.position_type = 'CUSTOMER_DEPOSIT_POSITION' AND m.direction = 'INCREASE' AND m.amount = net
                AND m.resulting_position = p.customer_deposit_position AND p.deposit_change_transaction_id = NEW.recording_transaction_id
                AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = liability_code)
                AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = backing_code))
    THEN
        RAISE EXCEPTION 'Loan disbursement effects do not reconcile' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (
        WITH expected(kind, reference, label) AS (
            VALUES ('LOAN', origination.loan_id::text, origination.loan_id::text),
                ('BRANCH', origination.lending_branch_id::text, branch_name),
                ('ACCOUNT', destination.id::text, destination.account_number)
        ), actual AS (
            SELECT party_type, party_reference, display_snapshot FROM transaction_party WHERE financial_transaction_id = NEW.id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) THEN
        RAISE EXCEPTION 'Loan disbursement parties do not reconcile' USING ERRCODE = '23514';
    END IF;
    IF EXISTS (SELECT FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
        WHERE e.financial_transaction_id = NEW.id AND (
            a.status <> 'ACTIVE' OR a.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        )) OR EXISTS (
        WITH expected(code, side, amount) AS (
            VALUES ('LOAN_RECEIVABLES', 'DEBIT', NEW.amount), (funds_code, 'CREDIT', NEW.amount),
                (backing_code, 'DEBIT', net), (liability_code, 'CREDIT', net)
            UNION ALL SELECT 'LOAN_FEE_BACKING', 'DEBIT', NEW.fee_amount WHERE NEW.fee_amount > 0
            UNION ALL SELECT 'FEE_INCOME', 'CREDIT', NEW.fee_amount WHERE NEW.fee_amount > 0
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id = NEW.id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) THEN
        RAISE EXCEPTION 'Invalid loan disbursement journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER validate_loan_disbursement AFTER INSERT ON financial_transaction
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.transaction_type = 'LOAN_DISBURSEMENT')
    EXECUTE FUNCTION validate_loan_disbursement();

CREATE FUNCTION protect_loan_ledger_account() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' OR (TG_OP = 'INSERT' AND NEW.balance <> 0) THEN
        RAISE EXCEPTION 'Loan accounting positions open at zero and cannot be deleted' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER protect_new_loan_ledger_account BEFORE INSERT ON ledger_account
    FOR EACH ROW WHEN (NEW.account_code IN ('LOAN_RECEIVABLES', 'LOAN_FEE_BACKING'))
    EXECUTE FUNCTION protect_loan_ledger_account();
CREATE TRIGGER retain_loan_ledger_account BEFORE DELETE ON ledger_account
    FOR EACH ROW WHEN (OLD.account_code IN ('LOAN_RECEIVABLES', 'LOAN_FEE_BACKING'))
    EXECUTE FUNCTION protect_loan_ledger_account();

CREATE FUNCTION validate_loan_ledger_delta() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    loan_event UUID;
BEGIN
    SELECT id INTO loan_event FROM financial_transaction
        WHERE recording_transaction_id = pg_current_xact_id() AND transaction_type = 'LOAN_DISBURSEMENT';
    IF loan_event IS NOT NULL OR NEW.account_code IN ('LOAN_RECEIVABLES', 'LOAN_FEE_BACKING') THEN
        IF OLD.balance_change_transaction_id = pg_current_xact_id() OR NOT EXISTS (
            SELECT FROM ledger_entry WHERE financial_transaction_id = loan_event AND ledger_account_id = NEW.id
                AND NEW.balance - OLD.balance = CASE
                    WHEN (NEW.account_type IN ('ASSET', 'EXPENSE')) = (entry_type = 'DEBIT') THEN amount
                    ELSE -amount END
        ) THEN
            RAISE EXCEPTION 'Loan ledger balance changes require matching disbursement entries' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_loan_ledger_delta AFTER UPDATE OF balance ON ledger_account
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance)
    EXECUTE FUNCTION validate_loan_ledger_delta();
