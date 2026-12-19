CREATE INDEX ix_branch_transfer_due ON branch_transfer_request (scheduled_at, id)
    WHERE status IN ('SCHEDULED', 'PROCESSING');

CREATE OR REPLACE FUNCTION guard_branch_transfer_request() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    validity JSONB;
    reviewer_assignment UUID;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT value INTO validity FROM configuration_history
        WHERE version = NEW.validity_policy_version AND setting_key = 'branchTransferValidityPolicy';
        PERFORM id FROM account WHERE id = NEW.account_id AND customer_id = NEW.customer_id
            AND branch_id = NEW.source_branch_id AND status = 'ACTIVE' FOR UPDATE;
        IF NOT FOUND OR validity IS NULL OR NEW.valid_till - NEW.created_at <>
                make_interval(hours => 24 * (validity->>'validityDays')::integer)
            OR NEW.status <> 'PENDING_CURRENT_BRANCH_APPROVAL'
            OR EXISTS (SELECT FROM account_closure_request WHERE account_id = NEW.account_id
                AND status = 'PENDING' AND valid_till > clock_timestamp())
            OR NOT EXISTS (SELECT FROM branch s JOIN branch d ON d.id = NEW.destination_branch_id
                WHERE s.id = NEW.source_branch_id AND s.status = 'ACTIVE' AND d.status = 'ACTIVE'
                AND s.current_manager_id <> d.current_manager_id) THEN
            RAISE EXCEPTION 'Invalid branch transfer submission' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF TG_OP = 'DELETE' THEN
        IF OLD.status NOT IN ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL') THEN
            RAISE EXCEPTION 'Resolved and scheduled transfer records are permanent' USING ERRCODE = '23514';
        END IF;
        RETURN OLD;
    END IF;

    IF (NEW.id, NEW.account_id, NEW.customer_id, NEW.source_branch_id, NEW.destination_branch_id,
            NEW.reason, NEW.created_at, NEW.valid_till, NEW.validity_policy_version)
        IS DISTINCT FROM (OLD.id, OLD.account_id, OLD.customer_id, OLD.source_branch_id, OLD.destination_branch_id,
            OLD.reason, OLD.created_at, OLD.valid_till, OLD.validity_policy_version)
        OR OLD.source_reviewed_at IS NOT NULL AND
            (NEW.source_reviewed_at, NEW.source_manager_id, NEW.source_assignment_id, NEW.source_review_reason)
            IS DISTINCT FROM (OLD.source_reviewed_at, OLD.source_manager_id, OLD.source_assignment_id, OLD.source_review_reason)
        OR OLD.destination_reviewed_at IS NOT NULL AND
            (NEW.destination_reviewed_at, NEW.destination_manager_id, NEW.destination_assignment_id, NEW.destination_review_reason)
            IS DISTINCT FROM (OLD.destination_reviewed_at, OLD.destination_manager_id, OLD.destination_assignment_id, OLD.destination_review_reason)
        OR NOT (CASE OLD.status
            WHEN 'PENDING_CURRENT_BRANCH_APPROVAL' THEN NEW.status IN ('PENDING_DESTINATION_BRANCH_APPROVAL', 'CANCELLED')
                OR NEW.status = 'REJECTED' AND NEW.outcome = 'SOURCE_REJECTED'
            WHEN 'PENDING_DESTINATION_BRANCH_APPROVAL' THEN NEW.status IN ('SCHEDULED', 'CANCELLED')
                OR NEW.status = 'REJECTED' AND NEW.outcome = 'DESTINATION_REJECTED'
            WHEN 'SCHEDULED' THEN NEW.status IN ('SCHEDULED', 'PROCESSING')
            WHEN 'PROCESSING' THEN NEW.status IN ('SCHEDULED', 'COMPLETED', 'FAILED')
            ELSE false END)
        OR (OLD.status IN ('SCHEDULED', 'PROCESSING') AND (
            (NEW.status = 'SCHEDULED' AND NEW.scheduled_at <= OLD.scheduled_at)
            OR (NEW.status <> 'SCHEDULED' AND NEW.scheduled_at IS DISTINCT FROM OLD.scheduled_at)
            OR (NEW.resolved_at IS NOT NULL AND NEW.resolved_at >= OLD.scheduled_at + interval '2 hours')))
        OR (NEW.status = 'CANCELLED' AND NEW.source_reviewed_at IS DISTINCT FROM OLD.source_reviewed_at) THEN
        RAISE EXCEPTION 'Invalid branch transfer state transition' USING ERRCODE = '23514';
    END IF;
    IF OLD.source_reviewed_at IS NULL AND NEW.source_reviewed_at IS NOT NULL THEN
        reviewer_assignment := NEW.source_assignment_id;
    ELSIF OLD.destination_reviewed_at IS NULL AND NEW.destination_reviewed_at IS NOT NULL THEN
        reviewer_assignment := NEW.destination_assignment_id;
    END IF;
    IF reviewer_assignment IS NOT NULL AND NOT EXISTS (
        SELECT FROM branch_manager_assignment a JOIN branch b ON b.id = a.branch_id
        WHERE a.id = reviewer_assignment AND a.status = 'ACTIVE' AND b.status = 'ACTIVE'
            AND b.current_manager_id = a.manager_id
    ) THEN
        RAISE EXCEPTION 'Transfer review requires the current branch assignment' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION reconcile_branch_transfer_outcome() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.status = 'COMPLETED') <> EXISTS (SELECT FROM account_branch_relocation r
            WHERE r.request_id = NEW.id AND r.recording_transaction_id = pg_current_xact_id()) THEN
        RAISE EXCEPTION 'Branch transfer outcome must match its relocation evidence' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER reconcile_branch_transfer_outcome AFTER UPDATE OF status ON branch_transfer_request
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.status IN ('COMPLETED', 'FAILED'))
    EXECUTE FUNCTION reconcile_branch_transfer_outcome();

CREATE OR REPLACE FUNCTION guard_relocation_evidence() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.recording_transaction_id IS DISTINCT FROM pg_current_xact_id()
        OR NOT EXISTS (SELECT FROM account WHERE id = NEW.account_id AND customer_id = NEW.customer_id
            AND branch_id = NEW.source_branch_id AND status = 'ACTIVE' AND balance = NEW.amount)
        OR NOT EXISTS (SELECT FROM branch_financial_position WHERE branch_id = NEW.source_branch_id
            AND customer_deposit_position = NEW.source_before)
        OR NOT EXISTS (SELECT FROM branch_financial_position WHERE branch_id = NEW.destination_branch_id
            AND customer_deposit_position = NEW.destination_before)
        OR (NEW.request_id IS NOT NULL AND NOT EXISTS (SELECT FROM branch_transfer_request r
            WHERE r.id = NEW.request_id AND (r.account_id, r.customer_id, r.source_branch_id, r.destination_branch_id)
                = (NEW.account_id, NEW.customer_id, NEW.source_branch_id, NEW.destination_branch_id)
            AND r.status = 'PROCESSING' AND NEW.moved_at >= r.scheduled_at
            AND NEW.moved_at < r.scheduled_at + interval '2 hours'))
        OR (NEW.financial_transaction_id IS NOT NULL AND NOT EXISTS (
            SELECT FROM financial_transaction f WHERE f.id = NEW.financial_transaction_id
            AND f.recording_transaction_id = NEW.recording_transaction_id
            AND f.transaction_type = 'ACCOUNT_BRANCH_RELOCATION' AND f.amount = NEW.amount AND f.transaction_at >= NEW.moved_at))
    THEN
        RAISE EXCEPTION 'Relocation evidence must match the current account and deposit positions' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION require_completed_transfer_relocation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM branch_transfer_request r WHERE r.id = NEW.request_id AND r.status = 'COMPLETED') THEN
        RAISE EXCEPTION 'A request relocation must complete in its posting transaction' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER require_completed_transfer_relocation AFTER INSERT ON account_branch_relocation
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (NEW.request_id IS NOT NULL)
    EXECUTE FUNCTION require_completed_transfer_relocation();

ALTER TABLE loan_application ADD COLUMN review_branch_id UUID REFERENCES branch (id),
    ADD COLUMN review_relocation_id UUID REFERENCES account_branch_relocation (id),
    ADD CHECK ((review_branch_id IS NULL) = (review_relocation_id IS NULL));
CREATE INDEX ix_loan_application_live_review_branch ON loan_application (coalesce(review_branch_id, branch_id), created_at, id);
CREATE INDEX ix_loan_application_owner_review_branch ON loan_application (customer_id, coalesce(review_branch_id, branch_id))
    WHERE status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS');

ALTER TABLE credit_card_application ADD COLUMN submitted_branch_snapshot UUID REFERENCES branch (id),
    ADD COLUMN review_relocation_id UUID REFERENCES account_branch_relocation (id),
    ADD CHECK ((submitted_branch_snapshot IS NULL) = (review_relocation_id IS NULL));
ALTER TABLE credit_card ADD COLUMN limit_review_branch_id UUID REFERENCES branch (id),
    ADD COLUMN limit_review_relocation_id UUID REFERENCES account_branch_relocation (id),
    ADD CHECK ((limit_review_branch_id IS NULL) = (limit_review_relocation_id IS NULL));
ALTER TABLE card_limit_request ADD COLUMN live_review_branch_id UUID REFERENCES branch (id),
    ADD CHECK (credit_card_id IS NOT NULL OR live_review_branch_id IS NULL);
CREATE INDEX ix_credit_limit_live_queue ON card_limit_request
    (coalesce(reviewed_branch_id, live_review_branch_id, submitted_branch_id), created_at DESC, id)
    WHERE credit_card_id IS NOT NULL;

CREATE FUNCTION relocation_matches_review_scope(relocation UUID, owner UUID, source UUID, destination UUID)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT EXISTS (SELECT FROM account_branch_relocation r
        WHERE r.id = relocation AND r.recording_transaction_id = pg_current_xact_id()
        AND (r.customer_id, r.source_branch_id, r.destination_branch_id) = (owner, source, destination))
$$;

CREATE FUNCTION guard_credit_application_relocation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.review_relocation_id IS NOT NULL THEN
            RAISE EXCEPTION 'Credit application cannot start with relocation history' USING ERRCODE = '23514';
        END IF;
    ELSIF (NEW.branch_id, NEW.submitted_branch_snapshot, NEW.review_relocation_id)
            IS DISTINCT FROM (OLD.branch_id, OLD.submitted_branch_snapshot, OLD.review_relocation_id) THEN
        IF NEW.branch_id = OLD.branch_id OR NEW.status <> 'APPLICATION' OR OLD.status <> 'APPLICATION'
            OR NEW.submitted_branch_snapshot IS DISTINCT FROM coalesce(OLD.submitted_branch_snapshot, OLD.branch_id)
            OR NOT relocation_matches_review_scope(NEW.review_relocation_id, OLD.customer_id, OLD.branch_id, NEW.branch_id) THEN
            RAISE EXCEPTION 'Credit application routing requires a pending application and relocation evidence' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_credit_application_relocation BEFORE INSERT OR UPDATE ON credit_card_application
    FOR EACH ROW EXECUTE FUNCTION guard_credit_application_relocation();

CREATE FUNCTION guard_credit_card_limit_routing() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.limit_review_branch_id IS NOT NULL THEN
            RAISE EXCEPTION 'Credit card cannot start with a relocated review branch' USING ERRCODE = '23514';
        END IF;
    ELSIF (NEW.limit_review_branch_id, NEW.limit_review_relocation_id)
            IS DISTINCT FROM (OLD.limit_review_branch_id, OLD.limit_review_relocation_id)
        AND NOT relocation_matches_review_scope(NEW.limit_review_relocation_id, OLD.customer_id,
            coalesce(OLD.limit_review_branch_id, OLD.issuance_branch_id), NEW.limit_review_branch_id) THEN
        RAISE EXCEPTION 'Credit card review routing requires relocation evidence' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_credit_card_limit_routing BEFORE INSERT OR UPDATE ON credit_card
    FOR EACH ROW EXECUTE FUNCTION guard_credit_card_limit_routing();

CREATE FUNCTION guard_credit_limit_request_routing() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.credit_card_id IS NULL THEN
        RETURN NEW;
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NOT EXISTS (SELECT FROM credit_card c WHERE c.id = NEW.credit_card_id
            AND c.limit_review_branch_id IS NOT DISTINCT FROM NEW.live_review_branch_id) THEN
            RAISE EXCEPTION 'Credit limit review must start in the current review branch' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.live_review_branch_id IS DISTINCT FROM OLD.live_review_branch_id THEN
        IF NEW.status <> 'PENDING' OR OLD.status <> 'PENDING' OR NOT EXISTS (
            SELECT FROM credit_card c WHERE c.id = OLD.credit_card_id AND c.limit_review_branch_id = NEW.live_review_branch_id
            AND relocation_matches_review_scope(c.limit_review_relocation_id, OLD.customer_id,
                coalesce(OLD.live_review_branch_id, OLD.submitted_branch_id), NEW.live_review_branch_id)
        ) THEN
            RAISE EXCEPTION 'Credit limit review routing requires relocation evidence' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_credit_limit_request_routing BEFORE INSERT OR UPDATE ON card_limit_request
    FOR EACH ROW EXECUTE FUNCTION guard_credit_limit_request_routing();

CREATE OR REPLACE FUNCTION guard_loan_application() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    submitted_terms JSONB;
    validity JSONB;
    offer_validity JSONB;
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.review_branch_id IS NOT NULL THEN
            RAISE EXCEPTION 'Loan application cannot start with a relocated review branch' USING ERRCODE = '23514';
        END IF;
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
        IF NEW.branch_id IS DISTINCT FROM OLD.branch_id OR
            (NEW.review_branch_id, NEW.review_relocation_id) IS DISTINCT FROM (OLD.review_branch_id, OLD.review_relocation_id)
            AND (NEW.status <> OLD.status OR NEW.status NOT IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS')
                OR NOT relocation_matches_review_scope(NEW.review_relocation_id, OLD.customer_id,
                    coalesce(OLD.review_branch_id, OLD.branch_id), NEW.review_branch_id)) THEN
            RAISE EXCEPTION 'Loan review scope requires relocation evidence' USING ERRCODE = '23514';
        END IF;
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
        AND (TG_OP = 'INSERT' OR NEW.destination_revision IS DISTINCT FROM OLD.destination_revision
            OR (NEW.review_branch_id IS DISTINCT FROM OLD.review_branch_id AND NOT NEW.replacement_required))
        AND NOT EXISTS (SELECT 1 FROM account WHERE id = NEW.disbursement_account_id
            AND customer_id = NEW.customer_id AND branch_id = coalesce(NEW.review_branch_id, NEW.branch_id)
            AND status = 'ACTIVE') THEN
        RAISE EXCEPTION 'Loan destination must be an active owned account in the review branch' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION validate_loan_disbursement() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
        OR (application.customer_id, coalesce(application.review_branch_id, application.branch_id), application.disbursement_account_id)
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
