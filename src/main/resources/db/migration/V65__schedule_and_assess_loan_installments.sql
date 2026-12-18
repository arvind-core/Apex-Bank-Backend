ALTER TABLE loan_emi DROP CONSTRAINT chk_emi_servicing_state,
    ADD CONSTRAINT chk_emi_servicing_state CHECK ((status IN ('PENDING', 'OVERDUE') AND paid_at IS NULL)
        OR (status = 'PAID' AND paid_at IS NOT NULL AND isfinite(paid_at)));
CREATE INDEX ix_loan_emi_due_check ON loan_emi (due_date, id) WHERE status = 'PENDING';

CREATE TABLE loan_emi_outcome (
    installment_id UUID PRIMARY KEY,
    loan_id UUID NOT NULL,
    reason VARCHAR(32) NOT NULL CHECK (reason IN ('INSTALLMENT_PAID_ON_TIME', 'INSTALLMENT_MISSED')),
    effective_at TIMESTAMPTZ NOT NULL CHECK (isfinite(effective_at)),
    observed_at TIMESTAMPTZ NOT NULL CHECK (isfinite(observed_at) AND observed_at >= effective_at),
    assessed_charge NUMERIC(19,2) NOT NULL CHECK (assessed_charge BETWEEN 0 AND 10000),
    FOREIGN KEY (installment_id, loan_id) REFERENCES loan_emi(id, loan_id)
);
CREATE INDEX ix_loan_emi_miss ON loan_emi_outcome(loan_id) WHERE reason = 'INSTALLMENT_MISSED';
CREATE TRIGGER immutable_loan_emi_outcome BEFORE UPDATE OR DELETE ON loan_emi_outcome
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_loan_emi_outcome BEFORE TRUNCATE ON loan_emi_outcome
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE TABLE loan_collection_slot (
    installment_id UUID NOT NULL,
    loan_id UUID NOT NULL,
    slot SMALLINT NOT NULL CHECK (slot BETWEEN 0 AND 2),
    opens_at TIMESTAMPTZ NOT NULL CHECK (isfinite(opens_at)),
    closes_at TIMESTAMPTZ NOT NULL CHECK (isfinite(closes_at) AND closes_at > opens_at),
    outcome VARCHAR(32) CHECK (outcome IN ('PAID', 'INSUFFICIENT_FUNDS', 'MISSED_WINDOW',
        'BLOCKED_BY_ARREARS', 'SOURCE_UNAVAILABLE', 'SATISFIED')),
    finished_at TIMESTAMPTZ CHECK (isfinite(finished_at)),
    financial_transaction_id UUID UNIQUE REFERENCES loan_payment(financial_transaction_id),
    PRIMARY KEY (installment_id, slot),
    FOREIGN KEY (installment_id, loan_id) REFERENCES loan_emi(id, loan_id),
    CHECK ((outcome IS NULL) = (finished_at IS NULL)),
    CHECK ((coalesce(outcome IN ('PAID', 'INSUFFICIENT_FUNDS'), false)) = (financial_transaction_id IS NOT NULL)),
    CHECK (outcome IS DISTINCT FROM 'MISSED_WINDOW' OR finished_at >= closes_at),
    CHECK (outcome IN ('MISSED_WINDOW', 'SATISFIED') OR finished_at >= opens_at AND finished_at < closes_at)
);
CREATE INDEX ix_loan_collection_ready ON loan_collection_slot(opens_at, installment_id, slot)
    WHERE outcome IS NULL;
CREATE INDEX ix_loan_collection_expired ON loan_collection_slot(closes_at, installment_id, slot)
    WHERE outcome IS NULL;

CREATE FUNCTION loan_collection_windows(due DATE, contract loan)
RETURNS TABLE (slot SMALLINT, opens_at TIMESTAMPTZ, closes_at TIMESTAMPTZ) LANGUAGE SQL AS $$
    SELECT s.slot::smallint, ((due + s.delay) + contract.automatic_debit_time) AT TIME ZONE 'Asia/Kolkata',
        (due + s.delay + 1)::timestamp AT TIME ZONE 'Asia/Kolkata'
    FROM (VALUES (0, 0), (1, contract.first_retry_days), (2, contract.final_retry_days)) AS s(slot, delay)
$$;

INSERT INTO loan_collection_slot (installment_id, loan_id, slot, opens_at, closes_at)
SELECT e.id, l.id, s.slot, s.opens_at, s.closes_at
FROM loan_emi e JOIN loan l ON l.id = e.loan_id CROSS JOIN LATERAL loan_collection_windows(e.due_date, l) s
WHERE e.status = 'PENDING' AND l.status = 'ACTIVE';

CREATE FUNCTION open_loan_collection_windows() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO loan_collection_slot (installment_id, loan_id, slot, opens_at, closes_at)
    SELECT NEW.id, l.id, s.slot, s.opens_at, s.closes_at
    FROM loan l CROSS JOIN LATERAL loan_collection_windows(NEW.due_date, l) s WHERE l.id = NEW.loan_id;
    RETURN NEW;
END;
$$;
CREATE TRIGGER open_loan_collection_windows AFTER INSERT ON loan_emi
    FOR EACH ROW EXECUTE FUNCTION open_loan_collection_windows();

CREATE FUNCTION guard_loan_collection_slot() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.outcome IS NOT NULL OR NOT EXISTS (SELECT FROM loan_emi e JOIN loan l ON l.id = e.loan_id
            CROSS JOIN LATERAL loan_collection_windows(e.due_date, l) w
            JOIN loan_origination o ON o.loan_id = l.id JOIN financial_transaction f ON f.id = o.financial_transaction_id
            WHERE e.id = NEW.installment_id AND w.slot = NEW.slot AND w.opens_at = NEW.opens_at AND w.closes_at = NEW.closes_at
                AND f.recording_transaction_id = pg_current_xact_id()) THEN
            RAISE EXCEPTION 'Collection windows must belong to the originating schedule' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF OLD.outcome IS NOT NULL OR NEW.outcome IS NULL
            OR (NEW.installment_id, NEW.loan_id, NEW.slot, NEW.opens_at, NEW.closes_at)
                IS DISTINCT FROM (OLD.installment_id, OLD.loan_id, OLD.slot, OLD.opens_at, OLD.closes_at)
            OR (NEW.outcome = 'SATISFIED' AND NOT EXISTS (SELECT FROM loan_emi e
                WHERE e.id = NEW.installment_id AND e.status = 'PAID' AND e.paid_at <= NEW.finished_at))
            OR (NEW.outcome = 'BLOCKED_BY_ARREARS' AND NOT EXISTS (SELECT FROM loan_emi e JOIN loan_emi prior
                ON prior.loan_id = e.loan_id AND prior.installment_number < e.installment_number
                WHERE e.id = NEW.installment_id AND prior.status IN ('PENDING', 'OVERDUE')))
            OR (NEW.financial_transaction_id IS NOT NULL AND NOT EXISTS (SELECT FROM financial_transaction f
                WHERE f.id = NEW.financial_transaction_id AND f.transaction_type = 'LOAN_PAYMENT'
                    AND f.payment_method = 'LOAN_EMI_AUTOMATIC' AND f.transaction_at = NEW.finished_at
                    AND f.recording_transaction_id = pg_current_xact_id())) THEN
            RAISE EXCEPTION 'Collection outcomes are recorded once against their stored window' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_loan_collection_slot BEFORE INSERT OR UPDATE ON loan_collection_slot
    FOR EACH ROW EXECUTE FUNCTION guard_loan_collection_slot();
CREATE TRIGGER immutable_loan_collection_slot BEFORE DELETE ON loan_collection_slot
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_loan_collection_slot BEFORE TRUNCATE ON loan_collection_slot
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

ALTER TABLE loan_payment ALTER COLUMN proof_ref DROP NOT NULL, ALTER COLUMN submission_digest DROP NOT NULL,
    ADD CONSTRAINT chk_loan_payment_proof_shape CHECK ((proof_ref IS NULL) = (submission_digest IS NULL));
ALTER TABLE financial_transaction DROP CONSTRAINT chk_loan_payment_method,
    ADD CONSTRAINT chk_loan_payment_method CHECK (transaction_type <> 'LOAN_PAYMENT' OR (payment_method IS NOT NULL
        AND payment_method IN ('LOAN_EMI_DUE', 'LOAN_EMI_ADVANCE', 'LOAN_EMI_AUTOMATIC')));

ALTER TABLE trust_score_history DROP CONSTRAINT chk_trust_score_decision,
    ADD CONSTRAINT chk_trust_score_decision CHECK (
        num_nonnulls(source_type, source_id, outcome_family, effective_at, weight, policy_version) IN (0, 6)
        AND (source_type IS NULL OR (
            previous_score IS NOT NULL AND isfinite(effective_at) AND effective_at <= created_at
            AND new_score = greatest(1, least(100, previous_score + weight))
            AND ((source_type = 'CREDIT_CARD_BILLING_CYCLE' AND outcome_family = 'STATEMENT_REPAYMENT'
                AND CASE reason WHEN 'STATEMENT_PAID_IN_FULL' THEN weight BETWEEN 0 AND 100
                    WHEN 'STATEMENT_MINIMUM_MET' THEN weight BETWEEN 0 AND 100
                    WHEN 'STATEMENT_MINIMUM_MISSED' THEN weight BETWEEN -100 AND 0 ELSE false END)
                OR (source_type = 'LOAN_INSTALLMENT' AND outcome_family = 'INSTALLMENT_REPAYMENT'
                    AND CASE reason WHEN 'INSTALLMENT_PAID_ON_TIME' THEN weight BETWEEN 0 AND 100
                        WHEN 'INSTALLMENT_MISSED' THEN weight BETWEEN -100 AND 0 ELSE false END)
                OR (source_type = 'LOAN' AND outcome_family = 'LOAN_PAYOFF'
                    AND reason = 'LOAN_PAID_OFF_CLEANLY' AND weight BETWEEN 0 AND 100))
        ))
    );

CREATE FUNCTION loan_score_matches(owner UUID, source UUID, kind TEXT, family TEXT, reason_name TEXT,
    effective TIMESTAMPTZ, policy_field TEXT) RETURNS BOOLEAN LANGUAGE SQL AS $$
    WITH effective_policy AS (
        SELECT version, value FROM configuration_history
        WHERE setting_key = 'trustScorePolicy' AND changed_at <= effective
        ORDER BY changed_at DESC, version DESC LIMIT 1
    )
    SELECT NOT EXISTS (SELECT FROM effective_policy) OR EXISTS (
        SELECT FROM trust_score_history h JOIN trust_score s ON s.id = h.trust_score_id
        JOIN effective_policy p ON p.version = h.policy_version
        WHERE s.customer_id = owner AND h.source_type = kind AND h.source_id = source AND h.outcome_family = family
            AND h.reason = reason_name AND h.effective_at = effective AND h.weight = (p.value->>policy_field)::integer
    )
$$;

CREATE FUNCTION validate_loan_emi_outcome() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    installment loan_emi%ROWTYPE;
    contract loan%ROWTYPE;
    deadline TIMESTAMPTZ;
BEGIN
    SELECT * INTO STRICT installment FROM loan_emi WHERE id = NEW.installment_id;
    SELECT * INTO STRICT contract FROM loan WHERE id = NEW.loan_id;
    deadline := (installment.due_date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata';
    IF (NEW.reason = 'INSTALLMENT_PAID_ON_TIME' AND (
            installment.status <> 'PAID' OR installment.paid_at IS DISTINCT FROM NEW.effective_at
            OR NEW.effective_at >= deadline OR NEW.assessed_charge <> 0))
        OR (NEW.reason = 'INSTALLMENT_MISSED' AND (
            NEW.effective_at <> deadline OR NEW.assessed_charge <> contract.overdue_fee
            OR installment.status = 'PENDING' OR installment.paid_at < deadline))
        OR NOT loan_score_matches(contract.customer_id, installment.id, 'LOAN_INSTALLMENT', 'INSTALLMENT_REPAYMENT',
            NEW.reason, NEW.effective_at,
            CASE NEW.reason WHEN 'INSTALLMENT_MISSED' THEN 'installmentMissed' ELSE 'installmentPaidOnTime' END)
    THEN
        RAISE EXCEPTION 'Installment outcome must reconcile to its deadline and effective score policy' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_loan_emi_outcome AFTER INSERT ON loan_emi_outcome
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_loan_emi_outcome();

CREATE FUNCTION validate_loan_payment_authorization(payment loan_payment, event financial_transaction, contract loan)
RETURNS BOOLEAN LANGUAGE SQL AS $$
    SELECT CASE WHEN event.payment_method = 'LOAN_EMI_AUTOMATIC' THEN
        payment.proof_ref IS NULL AND payment.source_account_id = contract.emi_payment_account_id
        AND EXISTS (SELECT FROM loan_collection_slot s JOIN loan_emi e ON e.id = s.installment_id
            WHERE s.financial_transaction_id = event.id AND s.loan_id = payment.loan_id AND s.finished_at = event.transaction_at
                AND ((event.status = 'SUCCESS' AND s.outcome = 'PAID' AND EXISTS (SELECT FROM loan_payment_allocation a
                    WHERE a.financial_transaction_id = event.id AND a.installment_id = s.installment_id))
                    OR (event.status = 'FAILED' AND s.outcome = 'INSUFFICIENT_FUNDS'))
                AND NOT EXISTS (SELECT FROM loan_emi prior WHERE prior.loan_id = s.loan_id
                    AND prior.installment_number < e.installment_number AND prior.status IN ('PENDING', 'OVERDUE')))
        ELSE payment.proof_ref IS NOT NULL AND
            has_consumed_loan_proof(payment.customer_id, payment.proof_ref, 'CUSTOMER_LOAN_EMI_PAYMENT',
                payment.submission_digest, event.transaction_at)
    END
$$;

CREATE OR REPLACE FUNCTION guard_loan_installment_update() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status NOT IN ('PENDING', 'OVERDUE')
        OR NOT (NEW.status = 'PAID' OR OLD.status = 'PENDING' AND NEW.status = 'OVERDUE')
        OR (to_jsonb(NEW) - ARRAY['status', 'paid_at']) <> (to_jsonb(OLD) - ARRAY['status', 'paid_at'])
        OR (NEW.status = 'OVERDUE' AND NOT EXISTS (SELECT FROM loan_emi_outcome WHERE installment_id = NEW.id
            AND reason = 'INSTALLMENT_MISSED'))
        OR (NEW.status = 'PAID' AND NOT EXISTS (SELECT FROM loan_payment_allocation a JOIN financial_transaction f ON f.id = a.financial_transaction_id
            WHERE a.installment_id = NEW.id AND f.transaction_type = 'LOAN_PAYMENT' AND f.status = 'SUCCESS'
                AND f.recording_transaction_id = pg_current_xact_id() AND f.transaction_at = NEW.paid_at)) THEN
        RAISE EXCEPTION 'EMI terms are immutable and settlement requires its financial allocation' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION validate_emi_allocations(event_id UUID, contract loan, method TEXT, posted_at TIMESTAMPTZ,
    principal_paid NUMERIC, interest_paid NUMERIC, charges_paid NUMERIC) RETURNS BOOLEAN LANGUAGE SQL AS $$
    WITH allocations AS (
        SELECT a.*, e.installment_number, e.status, e.paid_at, e.principal AS scheduled_principal,
            e.interest AS scheduled_interest, e.due_date
        FROM loan_payment_allocation a JOIN loan_emi e ON e.id = a.installment_id
        WHERE a.financial_transaction_id = event_id
    )
    SELECT (SELECT count(*) FROM allocations) > 0
        AND (method = 'LOAN_EMI_ADVANCE' OR (SELECT count(*) FROM allocations) = 1)
        AND (SELECT max(installment_number) - min(installment_number) + 1 = count(*) FROM allocations)
        AND (SELECT (sum(principal), sum(interest), sum(charges)) = (principal_paid, interest_paid, charges_paid) FROM allocations)
        AND NOT EXISTS (SELECT FROM allocations a LEFT JOIN loan_emi_outcome o ON o.installment_id = a.installment_id WHERE o.installment_id IS NULL OR a.status <> 'PAID' OR a.paid_at IS DISTINCT FROM posted_at
            OR (a.principal, a.interest) <> (a.scheduled_principal, a.scheduled_interest)
            OR (a.due_date > (posted_at AT TIME ZONE 'Asia/Kolkata')::date) <> (method = 'LOAN_EMI_ADVANCE')
            OR a.charges <> CASE WHEN a.due_date + contract.late_charge_days <= (posted_at AT TIME ZONE 'Asia/Kolkata')::date
                THEN o.assessed_charge ELSE 0 END)
        AND NOT EXISTS (SELECT FROM loan_emi e WHERE e.loan_id = contract.id
            AND e.installment_number < (SELECT min(installment_number) FROM allocations) AND e.status IN ('PENDING', 'OVERDUE'))
$$;

CREATE OR REPLACE FUNCTION validate_loan_payment() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    payment loan_payment%ROWTYPE;
    contract loan%ROWTYPE;
    source account%ROWTYPE;
    funds_code TEXT;
    backing_code TEXT;
    liability_code TEXT;
BEGIN
    SELECT * INTO STRICT payment FROM loan_payment WHERE financial_transaction_id = NEW.id;
    SELECT * INTO STRICT contract FROM loan WHERE id = payment.loan_id;
    SELECT * INTO STRICT source FROM account WHERE id = payment.source_account_id;
    IF source.status <> 'ACTIVE' OR source.branch_id <> payment.source_branch_id
        OR contract.servicing_branch_id <> payment.servicing_branch_id
        OR NEW.transaction_at < contract.originated_at
        OR NEW.amount <> payment.principal + payment.interest + payment.charges
        OR NOT validate_loan_payment_authorization(payment, NEW, contract)
        OR NOT EXISTS (SELECT FROM audit_log WHERE entity_type = 'FINANCIAL_TRANSACTION' AND entity_id = NEW.id::text
            AND action = CASE WHEN NEW.status = 'SUCCESS' THEN 'LOAN_PAYMENT_POSTED' ELSE 'LOAN_PAYMENT_DECLINED' END)
        OR EXISTS (SELECT FROM central_ledger_movement WHERE financial_transaction_id = NEW.id)
        OR EXISTS (
            WITH expected(kind, reference, label) AS (
                VALUES ('LOAN', contract.id::text, contract.id::text), ('ACCOUNT', source.id::text, source.account_number)
            ), actual AS (
                SELECT party_type, party_reference, display_snapshot FROM transaction_party WHERE financial_transaction_id = NEW.id
            )
            (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
            UNION ALL
            (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
        ) THEN
        RAISE EXCEPTION 'Loan payment context does not reconcile' USING ERRCODE = '23514';
    END IF;

    IF NEW.status = 'FAILED' THEN
        IF NEW.failure_reason <> 'INSUFFICIENT_FUNDS' OR source.balance >= NEW.amount
            OR EXISTS (SELECT FROM loan_payment_allocation WHERE financial_transaction_id = NEW.id)
            OR EXISTS (SELECT FROM transaction_account_effect WHERE financial_transaction_id = NEW.id)
            OR EXISTS (SELECT FROM branch_financial_movement WHERE financial_transaction_id = NEW.id)
            OR EXISTS (SELECT FROM ledger_entry WHERE financial_transaction_id = NEW.id) THEN
            RAISE EXCEPTION 'Failed loan payments cannot move funds' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    funds_code := 'BRANCH_FUNDS:' || contract.servicing_branch_id;
    backing_code := 'CUSTOMER_DEPOSIT_BACKING:' || source.branch_id;
    liability_code := 'CUSTOMER_DEPOSIT_LIABILITY:' || source.branch_id;
    IF NEW.fee_amount <> payment.charges OR contract.serviced_at IS DISTINCT FROM NEW.transaction_at
        OR NOT validate_emi_allocations(NEW.id, contract, NEW.payment_method, NEW.transaction_at,
            payment.principal, payment.interest, payment.charges)
        OR contract.outstanding_principal <> coalesce((SELECT sum(principal) FROM loan_emi
            WHERE loan_id = contract.id AND status IN ('PENDING', 'OVERDUE')), 0)
        OR (contract.status = 'CLOSED' AND NOT EXISTS (SELECT FROM loan_emi_outcome WHERE loan_id = contract.id
            AND reason = 'INSTALLMENT_MISSED') AND NOT loan_score_matches(contract.customer_id, contract.id,
                'LOAN', 'LOAN_PAYOFF', 'LOAN_PAID_OFF_CLEANLY', NEW.transaction_at, 'loanPaidOffCleanly'))
        OR source.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        OR (SELECT count(*) FROM transaction_account_effect WHERE financial_transaction_id = NEW.id) <> 1
        OR NOT EXISTS (SELECT FROM transaction_account_effect WHERE financial_transaction_id = NEW.id
            AND account_id = source.id AND direction = 'DEBIT' AND amount = NEW.amount AND resulting_balance = source.balance)
        OR (SELECT count(*) FROM branch_financial_movement WHERE financial_transaction_id = NEW.id) <> 2
        OR NOT EXISTS (SELECT FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            JOIN ledger_account a ON a.id = p.funding_account_id
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = contract.servicing_branch_id
                AND m.position_type = 'BRANCH_FUNDS' AND m.direction = 'INCREASE' AND m.amount = NEW.amount
                AND m.resulting_position = a.balance AND a.account_code = funds_code)
        OR NOT EXISTS (SELECT FROM branch_financial_movement m JOIN branch_financial_position p USING (branch_id)
            WHERE m.financial_transaction_id = NEW.id AND m.branch_id = source.branch_id
                AND m.position_type = 'CUSTOMER_DEPOSIT_POSITION' AND m.direction = 'DECREASE'
                AND m.amount = NEW.amount AND m.resulting_position = p.customer_deposit_position
                AND p.deposit_change_transaction_id = NEW.recording_transaction_id
                AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = backing_code)
                AND p.customer_deposit_position = (SELECT balance FROM ledger_account WHERE account_code = liability_code))
    THEN
        RAISE EXCEPTION 'Loan payment effects do not reconcile' USING ERRCODE = '23514';
    END IF;

    IF EXISTS (SELECT FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
        WHERE e.financial_transaction_id = NEW.id AND (
            a.status <> 'ACTIVE' OR a.balance_change_transaction_id IS DISTINCT FROM NEW.recording_transaction_id
        )) OR EXISTS (
        WITH expected(code, side, amount) AS (
            VALUES (liability_code, 'DEBIT', NEW.amount), (backing_code, 'CREDIT', NEW.amount),
                (funds_code, 'DEBIT', NEW.amount), ('LOAN_RECEIVABLES', 'CREDIT', payment.principal)
            UNION ALL SELECT 'LOAN_INTEREST_INCOME', 'CREDIT', payment.interest WHERE payment.interest > 0
            UNION ALL SELECT 'FEE_INCOME', 'CREDIT', payment.charges WHERE payment.charges > 0
        ), actual AS (
            SELECT a.account_code, e.entry_type, e.amount FROM ledger_entry e JOIN ledger_account a ON a.id = e.ledger_account_id
            WHERE e.financial_transaction_id = NEW.id
        )
        (SELECT * FROM expected EXCEPT ALL SELECT * FROM actual)
        UNION ALL
        (SELECT * FROM actual EXCEPT ALL SELECT * FROM expected)
    ) THEN
        RAISE EXCEPTION 'Invalid loan payment journal' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
