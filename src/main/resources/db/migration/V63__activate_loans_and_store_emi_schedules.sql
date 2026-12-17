CREATE TABLE loan (
    id UUID PRIMARY KEY REFERENCES loan_origination(loan_id),
    application_id UUID NOT NULL UNIQUE REFERENCES loan_application(id),
    customer_id UUID NOT NULL REFERENCES customer(id),
    loan_product_id UUID NOT NULL,
    product_version BIGINT NOT NULL,
    origination_branch_id UUID NOT NULL REFERENCES branch(id),
    servicing_branch_id UUID NOT NULL REFERENCES branch(id),
    disbursement_account_id UUID NOT NULL,
    emi_payment_account_id UUID NOT NULL,
    financial_transaction_id UUID NOT NULL UNIQUE REFERENCES financial_transaction(id),
    status VARCHAR(16) NOT NULL CHECK (status = 'ACTIVE'),
    originated_at TIMESTAMPTZ NOT NULL CHECK (isfinite(originated_at)),
    origination_date DATE NOT NULL CHECK (origination_date = (originated_at AT TIME ZONE 'Asia/Kolkata')::date),
    principal NUMERIC(19,2) NOT NULL CHECK (principal BETWEEN 1 AND 10000000),
    outstanding_principal NUMERIC(19,2) NOT NULL CHECK (outstanding_principal = principal),
    processing_fee NUMERIC(19,2) NOT NULL,
    net_proceeds NUMERIC(19,2) NOT NULL CHECK (net_proceeds > 0 AND net_proceeds < 'NaN'::numeric),
    annual_interest_rate NUMERIC(8,4) NOT NULL CHECK (annual_interest_rate BETWEEN 0 AND 60),
    processing_fee_rate NUMERIC(8,4) NOT NULL CHECK (processing_fee_rate BETWEEN 0 AND 10),
    early_closure_fee_rate NUMERIC(8,4) NOT NULL CHECK (early_closure_fee_rate BETWEEN 0 AND 10),
    overdue_fee NUMERIC(19,2) NOT NULL CHECK (overdue_fee BETWEEN 0 AND 10000),
    automatic_debit_time TIME NOT NULL,
    first_retry_days INTEGER NOT NULL CHECK (first_retry_days > 0),
    final_retry_days INTEGER NOT NULL CHECK (final_retry_days > first_retry_days),
    late_charge_days INTEGER NOT NULL CHECK (late_charge_days > 0),
    tenure_months INTEGER NOT NULL CHECK (tenure_months BETWEEN 1 AND 360),
    regular_emi NUMERIC(19,2) NOT NULL CHECK (regular_emi > 0 AND regular_emi < 'NaN'::numeric),
    final_emi NUMERIC(19,2) NOT NULL CHECK (final_emi > 0 AND final_emi < 'NaN'::numeric),
    total_interest NUMERIC(19,2) NOT NULL CHECK (total_interest >= 0 AND total_interest < 'NaN'::numeric),
    FOREIGN KEY (loan_product_id, product_version) REFERENCES loan_product_version(product_id, version),
    FOREIGN KEY (disbursement_account_id, customer_id) REFERENCES account(id, customer_id),
    FOREIGN KEY (emi_payment_account_id, customer_id) REFERENCES account(id, customer_id),
    CHECK (processing_fee = round(principal * processing_fee_rate / 100, 2)
        AND net_proceeds = principal - processing_fee)
);
CREATE INDEX ix_loan_owner_date ON loan(customer_id, origination_date, id);
CREATE INDEX ix_loan_active_payment_account ON loan(emi_payment_account_id) WHERE status = 'ACTIVE';

CREATE TABLE loan_emi (
    id UUID PRIMARY KEY,
    loan_id UUID NOT NULL REFERENCES loan(id) DEFERRABLE INITIALLY DEFERRED,
    installment_number INTEGER NOT NULL CHECK (installment_number BETWEEN 1 AND 360),
    due_date DATE NOT NULL CHECK (isfinite(due_date)),
    amount NUMERIC(19,2) NOT NULL CHECK (amount > 0 AND amount < 'NaN'::numeric),
    principal NUMERIC(19,2) NOT NULL CHECK (principal > 0 AND principal < 'NaN'::numeric),
    interest NUMERIC(19,2) NOT NULL CHECK (interest >= 0 AND interest < 'NaN'::numeric),
    remaining_principal NUMERIC(19,2) NOT NULL CHECK (remaining_principal >= 0 AND remaining_principal < 'NaN'::numeric),
    status VARCHAR(16) NOT NULL CHECK (status = 'PENDING'),
    paid_at TIMESTAMPTZ CHECK (paid_at IS NULL),
    UNIQUE (loan_id, installment_number),
    CHECK (amount = principal + interest)
);

CREATE TRIGGER immutable_loan_terms BEFORE UPDATE OR DELETE ON loan
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER immutable_loan_schedule BEFORE UPDATE OR DELETE ON loan_emi
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_loan_terms BEFORE TRUNCATE ON loan
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_loan_schedule BEFORE TRUNCATE ON loan_emi
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION guard_loan_installment_insert() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM loan_origination o JOIN financial_transaction f ON f.id = o.financial_transaction_id
        WHERE o.loan_id = NEW.loan_id AND f.recording_transaction_id = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'EMI schedules belong to the originating transaction' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_loan_installment_insert BEFORE INSERT ON loan_emi
    FOR EACH ROW EXECUTE FUNCTION guard_loan_installment_insert();

CREATE FUNCTION validate_loan_contract() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    contract loan%ROWTYPE;
    application loan_application%ROWTYPE;
    event financial_transaction%ROWTYPE;
    terms JSONB;
BEGIN
    SELECT * INTO contract FROM loan WHERE id = NEW.loan_id;
    SELECT * INTO STRICT application FROM loan_application WHERE id = NEW.application_id;
    SELECT * INTO STRICT event FROM financial_transaction WHERE id = NEW.financial_transaction_id;
    SELECT v.terms INTO terms FROM loan_product_version v
        WHERE v.product_id = application.loan_product_id AND v.version = application.product_version;
    IF contract.id IS NULL OR event.recording_transaction_id <> pg_current_xact_id()
        OR (contract.application_id, contract.customer_id, contract.loan_product_id, contract.product_version,
            contract.origination_branch_id, contract.servicing_branch_id, contract.disbursement_account_id,
            contract.emi_payment_account_id, contract.financial_transaction_id, contract.originated_at,
            contract.principal, contract.processing_fee, contract.tenure_months)
        IS DISTINCT FROM
            (application.id, application.customer_id, application.loan_product_id, application.product_version,
             NEW.lending_branch_id, NEW.lending_branch_id, NEW.destination_account_id, NEW.destination_account_id,
             event.id, event.transaction_at, event.amount, event.fee_amount, application.requested_tenure_months)
        OR (contract.annual_interest_rate, contract.processing_fee_rate, contract.early_closure_fee_rate, contract.overdue_fee)
        IS DISTINCT FROM ((terms->>'annual_interest_rate')::numeric, (terms->>'processing_fee_rate')::numeric,
            (terms->>'early_closure_fee_rate')::numeric, (terms->>'overdue_fee')::numeric)
        OR (SELECT count(*) FROM loan_emi WHERE loan_id = contract.id) <> contract.tenure_months
        OR (SELECT sum(principal) FROM loan_emi WHERE loan_id = contract.id) <> contract.principal
        OR (SELECT sum(interest) FROM loan_emi WHERE loan_id = contract.id) <> contract.total_interest
        OR EXISTS (
            SELECT FROM (
                SELECT e.*, row_number() OVER schedule AS ordinal,
                    lag(remaining_principal, 1, contract.principal) OVER schedule AS prior_principal
                FROM loan_emi e WHERE e.loan_id = contract.id
                WINDOW schedule AS (ORDER BY installment_number)
            ) e
            WHERE e.installment_number <> e.ordinal
                OR e.due_date <> (contract.origination_date + make_interval(months => e.installment_number))::date
                OR e.remaining_principal <> e.prior_principal - e.principal
                OR e.interest <> round(e.prior_principal * contract.annual_interest_rate / 1200, 2)
                OR e.amount <> CASE WHEN e.ordinal = contract.tenure_months THEN contract.final_emi ELSE contract.regular_emi END
        ) OR NOT EXISTS (SELECT FROM audit_log WHERE action = 'LOAN_DISBURSED' AND entity_type = 'LOAN'
            AND entity_id = contract.id::text)
    THEN
        RAISE EXCEPTION 'Loan contract, schedule and disbursement must reconcile' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_loan_contract AFTER INSERT ON loan_origination
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_loan_contract();

CREATE FUNCTION guard_loan_payment_source() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM loan WHERE emi_payment_account_id = NEW.id AND status = 'ACTIVE') THEN
        RAISE EXCEPTION 'An active loan needs an active EMI payment account' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_loan_payment_source BEFORE UPDATE OF status ON account
    FOR EACH ROW WHEN (OLD.status = 'ACTIVE' AND NEW.status <> 'ACTIVE') EXECUTE FUNCTION guard_loan_payment_source();

ALTER TABLE loan_application
    DROP CONSTRAINT loan_application_status_check,
    DROP CONSTRAINT chk_loan_review_shape,
    DROP CONSTRAINT chk_loan_offer_shape,
    DROP CONSTRAINT chk_loan_application_origination,
    DROP CONSTRAINT fk_application_origination,
    ADD COLUMN acceptance_proof_ref UUID UNIQUE,
    ADD COLUMN next_origination_attempt_at TIMESTAMPTZ,
    ADD COLUMN replacement_required BOOLEAN NOT NULL DEFAULT false,
    ADD CONSTRAINT loan_application_status_check CHECK (status IN (
        'PENDING_REVIEW', 'CANCELLED', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS', 'REJECTED', 'DECLINED', 'DISBURSED', 'EXPIRED')),
    ADD CONSTRAINT chk_loan_review_shape CHECK (
        (manager_decision IS NULL AND reviewing_manager_id IS NULL AND reviewed_at IS NULL AND review_reason IS NULL
            AND status NOT IN ('REJECTED', 'DECLINED', 'DISBURSED', 'EXPIRED'))
        OR (manager_decision IS NOT NULL AND reviewing_manager_id IS NOT NULL AND reviewed_at IS NOT NULL
            AND reviewed_at >= created_at AND reviewed_at < valid_till AND reviewed_at <= updated_at
            AND ((manager_decision = 'REJECT' AND status = 'REJECTED' AND review_reason ~ '[^[:space:]]')
                OR (manager_decision = 'APPROVE' AND status = 'DISBURSED' AND approved_amount = requested_amount)
                OR (manager_decision = 'APPROVE_WITH_DIFFERENT_AMOUNT'
                    AND status IN ('OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS', 'DECLINED', 'DISBURSED', 'EXPIRED')))) IS TRUE),
    ADD CONSTRAINT chk_loan_offer_shape CHECK (
        (offer_id IS NULL AND offer_validity_policy_version IS NULL AND offer_valid_till IS NULL
            AND ((manager_decision = 'APPROVE' AND approved_amount = requested_amount)
                OR (manager_decision IS DISTINCT FROM 'APPROVE' AND approved_amount IS NULL)) AND offer_responded_at IS NULL
            AND manager_decision IS DISTINCT FROM 'APPROVE_WITH_DIFFERENT_AMOUNT')
        OR (offer_id IS NOT NULL AND manager_decision = 'APPROVE_WITH_DIFFERENT_AMOUNT'
            AND offer_validity_policy_version IS NOT NULL AND offer_valid_till > reviewed_at AND isfinite(offer_valid_till)
            AND approved_amount BETWEEN 1 AND 10000000 AND approved_amount <> requested_amount
            AND ((status = 'OFFER_PENDING' AND offer_responded_at IS NULL)
                OR (status IN ('ACCEPTED_AWAITING_FUNDS', 'DECLINED', 'DISBURSED', 'EXPIRED') AND offer_responded_at BETWEEN reviewed_at AND updated_at
                    AND offer_responded_at < offer_valid_till))) IS TRUE),
    ADD CONSTRAINT chk_loan_acceptance_evidence CHECK (
        (acceptance_proof_ref IS NULL OR (offer_id IS NOT NULL AND status IN ('ACCEPTED_AWAITING_FUNDS', 'DISBURSED', 'EXPIRED')))
        AND (next_origination_attempt_at IS NOT NULL) = (acceptance_proof_ref IS NOT NULL AND status = 'ACCEPTED_AWAITING_FUNDS')
        AND (NOT replacement_required OR status = 'ACCEPTED_AWAITING_FUNDS')
    ),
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
            OR (OLD.status IN ('CANCELLED', 'REJECTED', 'DECLINED', 'DISBURSED', 'EXPIRED') AND NEW IS DISTINCT FROM OLD)
            OR (NEW.status <> OLD.status AND NOT (
                (OLD.status = 'PENDING_REVIEW' AND NEW.status IN ('OFFER_PENDING', 'CANCELLED', 'REJECTED', 'DISBURSED'))
                OR (OLD.status = 'OFFER_PENDING' AND NEW.status IN ('ACCEPTED_AWAITING_FUNDS', 'DECLINED'))
                OR (OLD.status = 'ACCEPTED_AWAITING_FUNDS' AND NEW.status IN ('DISBURSED', 'EXPIRED'))))
            OR (OLD.status = 'ACCEPTED_AWAITING_FUNDS' AND (NEW.acceptance_proof_ref, NEW.offer_responded_at)
                IS DISTINCT FROM (OLD.acceptance_proof_ref, OLD.offer_responded_at))
            OR (OLD.status = 'ACCEPTED_AWAITING_FUNDS' AND NEW.status = 'ACCEPTED_AWAITING_FUNDS'
                AND NEW.destination_revision <> OLD.destination_revision AND NEW.updated_at >= OLD.offer_valid_till)
            OR (NEW.status = 'EXPIRED' AND NEW.updated_at < OLD.offer_valid_till)
            OR (OLD.replacement_required AND NEW.status = 'DISBURSED')
            OR (OLD.replacement_required AND NEW.status = 'ACCEPTED_AWAITING_FUNDS' AND NOT NEW.replacement_required
                AND NEW.disbursement_account_id IS NOT DISTINCT FROM OLD.disbursement_account_id)
            OR (NEW.status <> OLD.status AND NEW.status <> 'EXPIRED' AND NEW.updated_at >= COALESCE(OLD.offer_valid_till, OLD.valid_till))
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


CREATE INDEX ix_loan_origination_recovery ON loan_application(next_origination_attempt_at, id)
    WHERE status = 'ACCEPTED_AWAITING_FUNDS' AND next_origination_attempt_at IS NOT NULL;

CREATE FUNCTION validate_loan_offer_acceptance() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM otp_challenge o JOIN customer c ON c.user_account_id = o.user_account_id
        WHERE c.id = NEW.customer_id AND o.challenge_reference = NEW.acceptance_proof_ref
            AND o.purpose = 'CUSTOMER_LOAN_OFFER_ACCEPTANCE' AND o.status = 'CONSUMED'
            AND o.consumed_at <= NEW.offer_responded_at) THEN
        RAISE EXCEPTION 'Loan acceptance requires its consumed customer proof' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE CONSTRAINT TRIGGER validate_loan_offer_acceptance AFTER UPDATE ON loan_application
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW
    WHEN (OLD.status = 'OFFER_PENDING' AND NEW.status = 'ACCEPTED_AWAITING_FUNDS')
    EXECUTE FUNCTION validate_loan_offer_acceptance();

CREATE FUNCTION guard_loan_contract_insert() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM loan_origination o JOIN financial_transaction f ON f.id = o.financial_transaction_id
        WHERE o.loan_id = NEW.id AND f.id = NEW.financial_transaction_id
            AND f.recording_transaction_id = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'Loan contracts belong to the transaction posting the disbursement' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_loan_contract_insert BEFORE INSERT ON loan
    FOR EACH ROW EXECUTE FUNCTION guard_loan_contract_insert();

CREATE FUNCTION guard_loan_payment_closure_request() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    PERFORM 1 FROM account WHERE id = NEW.account_id FOR UPDATE;
    IF EXISTS (SELECT FROM loan WHERE emi_payment_account_id = NEW.account_id AND status = 'ACTIVE') THEN
        RAISE EXCEPTION 'An active EMI payment account cannot enter closure' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
CREATE TRIGGER guard_loan_payment_closure_request BEFORE INSERT ON account_closure_request
    FOR EACH ROW WHEN (NEW.status = 'PENDING') EXECUTE FUNCTION guard_loan_payment_closure_request();
