ALTER TABLE loan_payment ADD COLUMN closure_fee NUMERIC(19,2) NOT NULL DEFAULT 0
    CHECK (closure_fee BETWEEN 0 AND charges);

ALTER TABLE loan_emi DROP CONSTRAINT chk_emi_servicing_state,
    ADD CONSTRAINT chk_emi_servicing_state CHECK ((status IN ('PENDING', 'OVERDUE') AND paid_at IS NULL)
        OR (status IN ('PAID', 'EARLY_SETTLED', 'WAIVED') AND paid_at IS NOT NULL AND isfinite(paid_at)));

ALTER TABLE financial_transaction DROP CONSTRAINT chk_loan_payment_method,
    ADD CONSTRAINT chk_loan_payment_method CHECK (transaction_type <> 'LOAN_PAYMENT' OR (payment_method IS NOT NULL
        AND payment_method IN ('LOAN_EMI_DUE', 'LOAN_EMI_ADVANCE', 'LOAN_EMI_AUTOMATIC', 'LOAN_EARLY_CLOSURE')));

ALTER FUNCTION validate_emi_allocations(UUID, loan, TEXT, TIMESTAMPTZ, NUMERIC, NUMERIC, NUMERIC)
    RENAME TO validate_regular_emi_allocations;

CREATE FUNCTION validate_early_emi_allocations(event_id UUID, contract loan, posted_at TIMESTAMPTZ,
    principal_paid NUMERIC, interest_paid NUMERIC, charges_paid NUMERIC) RETURNS BOOLEAN LANGUAGE SQL AS $$
    WITH booking AS (
        SELECT (posted_at AT TIME ZONE 'Asia/Kolkata')::date AS paid_date,
            round(principal_paid * contract.early_closure_fee_rate / 100, 2) AS fee
    ), schedule AS (
        SELECT e.*, lag(e.due_date, 1, contract.origination_date) OVER (ORDER BY e.installment_number) AS period_start
        FROM loan_emi e WHERE e.loan_id = contract.id
    ), allocation AS (
        SELECT e.*, a.principal AS collected_principal, a.interest AS collected_interest, a.charges AS collected_fee,
            o.assessed_charge,
            min(e.installment_number) FILTER (WHERE e.due_date > b.paid_date) OVER () AS first_future,
            b.paid_date
        FROM schedule e JOIN loan_payment_allocation a ON a.installment_id = e.id
        LEFT JOIN loan_emi_outcome o ON o.installment_id = e.id CROSS JOIN booking b
        WHERE a.financial_transaction_id = event_id
    )
    SELECT contract.status = 'CLOSED' AND contract.closed_at = posted_at
        AND NOT EXISTS (SELECT FROM schedule WHERE status IN ('PENDING', 'OVERDUE'))
        AND (SELECT count(*) FROM allocation) > 0
        AND (SELECT (sum(collected_principal), sum(collected_interest), sum(collected_fee) + (SELECT fee FROM booking))
            = (principal_paid, interest_paid, charges_paid) FROM allocation)
        AND NOT EXISTS (
            SELECT FROM allocation a WHERE
                a.status <> CASE WHEN a.due_date > a.paid_date THEN 'WAIVED' ELSE 'EARLY_SETTLED' END
                OR a.paid_at IS DISTINCT FROM posted_at OR a.collected_principal <> a.principal
                OR a.collected_interest <> CASE
                    WHEN a.due_date <= a.paid_date THEN a.interest
                    WHEN a.installment_number = a.first_future THEN
                        round(a.interest * greatest(0, least(a.paid_date - a.period_start, a.due_date - a.period_start))
                            / (a.due_date - a.period_start), 2)
                    ELSE 0 END
                OR (a.due_date <= a.paid_date AND a.assessed_charge IS NULL)
                OR a.collected_fee <> CASE WHEN a.due_date + contract.late_charge_days <= a.paid_date
                    THEN a.assessed_charge ELSE 0 END)
$$;

CREATE FUNCTION validate_emi_allocations(event_id UUID, contract loan, method TEXT, posted_at TIMESTAMPTZ,
    principal_paid NUMERIC, interest_paid NUMERIC, charges_paid NUMERIC) RETURNS BOOLEAN LANGUAGE SQL AS $$
    SELECT CASE WHEN method = 'LOAN_EARLY_CLOSURE' THEN
        validate_early_emi_allocations(event_id, contract, posted_at, principal_paid, interest_paid, charges_paid)
        ELSE validate_regular_emi_allocations(event_id, contract, method, posted_at, principal_paid, interest_paid, charges_paid)
    END
$$;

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
        'CUSTOMER_CREDIT_CARD_CREDIT_SETTLEMENT', 'CUSTOMER_LOAN_MANDATE', 'CUSTOMER_LOAN_OFFER_ACCEPTANCE',
        'CUSTOMER_LOAN_PAYMENT_ACCOUNT', 'CUSTOMER_LOAN_EMI_PAYMENT', 'CUSTOMER_LOAN_EARLY_CLOSURE')
);

ALTER TABLE otp_challenge DROP CONSTRAINT chk_loan_mandate_otp_binding;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_loan_mandate_otp_binding CHECK (
    purpose NOT IN ('CUSTOMER_LOAN_MANDATE', 'CUSTOMER_LOAN_OFFER_ACCEPTANCE',
        'CUSTOMER_LOAN_PAYMENT_ACCOUNT', 'CUSTOMER_LOAN_EMI_PAYMENT', 'CUSTOMER_LOAN_EARLY_CLOSURE') OR (
        user_account_id IS NOT NULL AND target_email IS NOT NULL
        AND request_fingerprint IS NOT NULL AND idempotency_key IS NOT NULL
        AND ((status = 'CONSUMED' AND context_payload IS NULL)
            OR (status IN ('PENDING', 'VERIFIED') AND context_payload IS NOT NULL
                AND context_payload ?& array['loanSubjectId', 'generation', 'authRevision']
                AND jsonb_typeof(context_payload->'loanSubjectId') = 'string'
                AND jsonb_typeof(context_payload->'generation') = 'string'
                AND jsonb_typeof(context_payload->'authRevision') = 'string'
                AND context_payload->>'loanSubjectId' ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
                AND context_payload->>'generation' ~ '^[0-9a-f]{64}$'
                AND context_payload->>'authRevision' ~ '^[0-9]+$'))
    )
);

CREATE OR REPLACE FUNCTION guard_loan_collection_slot() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
                WHERE e.id = NEW.installment_id AND e.status IN ('PAID', 'EARLY_SETTLED', 'WAIVED') AND e.paid_at <= NEW.finished_at))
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
CREATE OR REPLACE FUNCTION validate_loan_emi_outcome() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    installment loan_emi%ROWTYPE;
    contract loan%ROWTYPE;
    deadline TIMESTAMPTZ;
BEGIN
    SELECT * INTO STRICT installment FROM loan_emi WHERE id = NEW.installment_id;
    SELECT * INTO STRICT contract FROM loan WHERE id = NEW.loan_id;
    deadline := (installment.due_date + 1)::timestamp AT TIME ZONE 'Asia/Kolkata';
    IF (NEW.reason = 'INSTALLMENT_PAID_ON_TIME' AND (
            (installment.status NOT IN ('PAID', 'EARLY_SETTLED')
                OR (installment.status = 'EARLY_SETTLED'
                    AND installment.due_date > (NEW.effective_at AT TIME ZONE 'Asia/Kolkata')::date)) OR installment.paid_at IS DISTINCT FROM NEW.effective_at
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
CREATE OR REPLACE FUNCTION validate_loan_payment_authorization(payment loan_payment, event financial_transaction, contract loan)
RETURNS BOOLEAN LANGUAGE SQL AS $$
    SELECT CASE WHEN event.payment_method = 'LOAN_EARLY_CLOSURE' THEN
        payment.proof_ref IS NOT NULL
        AND (event.status = 'SUCCESS' OR payment.principal = contract.outstanding_principal)
        AND payment.closure_fee = round(payment.principal * contract.early_closure_fee_rate / 100, 2)
        AND has_consumed_loan_proof(payment.customer_id, payment.proof_ref, 'CUSTOMER_LOAN_EARLY_CLOSURE',
            payment.submission_digest, event.transaction_at)
        WHEN event.payment_method = 'LOAN_EMI_AUTOMATIC' THEN
        payment.proof_ref IS NULL AND payment.closure_fee = 0 AND payment.source_account_id = contract.emi_payment_account_id
        AND EXISTS (SELECT FROM loan_collection_slot s JOIN loan_emi e ON e.id = s.installment_id
            WHERE s.financial_transaction_id = event.id AND s.loan_id = payment.loan_id AND s.finished_at = event.transaction_at
                AND ((event.status = 'SUCCESS' AND s.outcome = 'PAID' AND EXISTS (SELECT FROM loan_payment_allocation a
                    WHERE a.financial_transaction_id = event.id AND a.installment_id = s.installment_id))
                    OR (event.status = 'FAILED' AND s.outcome = 'INSUFFICIENT_FUNDS'))
                AND NOT EXISTS (SELECT FROM loan_emi prior WHERE prior.loan_id = s.loan_id
                    AND prior.installment_number < e.installment_number AND prior.status IN ('PENDING', 'OVERDUE')))
        ELSE payment.proof_ref IS NOT NULL AND payment.closure_fee = 0 AND
            has_consumed_loan_proof(payment.customer_id, payment.proof_ref, 'CUSTOMER_LOAN_EMI_PAYMENT',
                payment.submission_digest, event.transaction_at)
    END
$$;

CREATE OR REPLACE FUNCTION guard_loan_installment_update() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.status NOT IN ('PENDING', 'OVERDUE')
        OR NOT (NEW.status IN ('PAID', 'EARLY_SETTLED', 'WAIVED') OR OLD.status = 'PENDING' AND NEW.status = 'OVERDUE')
        OR (to_jsonb(NEW) - ARRAY['status', 'paid_at']) <> (to_jsonb(OLD) - ARRAY['status', 'paid_at'])
        OR (NEW.status = 'OVERDUE' AND NOT EXISTS (SELECT FROM loan_emi_outcome WHERE installment_id = NEW.id
            AND reason = 'INSTALLMENT_MISSED'))
        OR (NEW.status IN ('PAID', 'EARLY_SETTLED', 'WAIVED') AND NOT EXISTS (SELECT FROM loan_payment_allocation a JOIN financial_transaction f ON f.id = a.financial_transaction_id
            WHERE a.installment_id = NEW.id AND f.transaction_type = 'LOAN_PAYMENT' AND f.status = 'SUCCESS'
                AND f.recording_transaction_id = pg_current_xact_id() AND f.transaction_at = NEW.paid_at)) THEN
        RAISE EXCEPTION 'EMI terms are immutable and settlement requires its financial allocation' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
