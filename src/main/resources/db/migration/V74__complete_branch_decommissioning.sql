ALTER TABLE branch_decommission ADD COLUMN lease_until TIMESTAMPTZ,
    ADD CONSTRAINT chk_branch_decommission_lease CHECK (
        (status = 'PROCESSING') = (lease_until IS NOT NULL)
        AND (lease_until IS NULL OR (isfinite(lease_until) AND lease_until > updated_at))),
    ADD CONSTRAINT chk_branch_decommission_outcome CHECK (outcome IS NULL OR outcome ~ '^[A-Z][A-Z0-9_]{0,59}$');

CREATE INDEX ix_loan_active_servicing_branch ON loan (servicing_branch_id, id) WHERE status = 'ACTIVE';
CREATE INDEX ix_loan_application_decommission_review
    ON loan_application (coalesce(review_branch_id, branch_id), id)
    WHERE status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS');
CREATE INDEX ix_credit_application_decommission_review ON credit_card_application (branch_id, id)
    WHERE status = 'APPLICATION';
CREATE INDEX ix_credit_card_live_servicing_branch ON credit_card (coalesce(limit_review_branch_id, issuance_branch_id), id)
    WHERE status <> 'CLOSED';

-- Expand only the V69 routing evidence constraints. Individual moves retain their original foreign keys.
DO $$
DECLARE
    route RECORD;
    old_check NAME;
BEGIN
    FOR route IN SELECT * FROM (VALUES
        ('loan_application', 'review_relocation_id'),
        ('credit_card_application', 'review_relocation_id'),
        ('credit_card', 'limit_review_relocation_id')
    ) routing(table_name, column_name)
    LOOP
        SELECT conname INTO STRICT old_check FROM pg_constraint
            WHERE contype = 'c' AND conrelid = to_regclass(route.table_name)
                AND position(route.column_name IN pg_get_constraintdef(oid)) > 0;
        EXECUTE format('ALTER TABLE %I DROP CONSTRAINT %I', route.table_name, old_check);
    END LOOP;
END;
$$;

ALTER TABLE loan_application ADD COLUMN review_decommission_id UUID REFERENCES branch_decommission (id),
    ADD CONSTRAINT chk_loan_application_route_evidence CHECK (
        num_nonnulls(review_relocation_id, review_decommission_id) = CASE WHEN review_branch_id IS NULL THEN 0 ELSE 1 END);
ALTER TABLE loan ADD COLUMN servicing_decommission_id UUID REFERENCES branch_decommission (id);
ALTER TABLE credit_card_application ADD COLUMN review_decommission_id UUID REFERENCES branch_decommission (id),
    ADD CONSTRAINT chk_credit_application_route_evidence CHECK (
        num_nonnulls(review_relocation_id, review_decommission_id) =
            CASE WHEN submitted_branch_snapshot IS NULL THEN 0 ELSE 1 END);
ALTER TABLE credit_card ADD COLUMN limit_review_decommission_id UUID REFERENCES branch_decommission (id),
    ADD CONSTRAINT chk_credit_card_route_evidence CHECK (
        num_nonnulls(limit_review_relocation_id, limit_review_decommission_id) =
            CASE WHEN limit_review_branch_id IS NULL THEN 0 ELSE 1 END);

CREATE FUNCTION valid_servicing_route(relocation UUID, decommission UUID, owner UUID, source UUID, destination UUID)
RETURNS BOOLEAN LANGUAGE SQL STABLE AS $$
    SELECT CASE WHEN decommission IS NULL THEN relocation_matches_review_scope(relocation, owner, source, destination)
        WHEN relocation IS NOT NULL THEN FALSE
        ELSE EXISTS (SELECT FROM branch_decommission d JOIN branch_decommission_settlement s ON s.operation_id = d.id
            WHERE d.id = decommission AND (d.source_branch_id, d.destination_branch_id) = (source, destination)
                AND d.status = 'PROCESSING' AND s.recording_transaction_id = pg_current_xact_id())
        END
$$;

CREATE OR REPLACE FUNCTION guard_credit_application_relocation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.review_relocation_id IS NOT NULL OR NEW.review_decommission_id IS NOT NULL THEN
            RAISE EXCEPTION 'Credit application cannot start with relocation history' USING ERRCODE = '23514';
        END IF;
    ELSIF (NEW.branch_id, NEW.submitted_branch_snapshot, NEW.review_relocation_id, NEW.review_decommission_id)
            IS DISTINCT FROM (OLD.branch_id, OLD.submitted_branch_snapshot, OLD.review_relocation_id, OLD.review_decommission_id) THEN
        IF NEW.branch_id = OLD.branch_id OR NEW.status <> 'APPLICATION' OR OLD.status <> 'APPLICATION'
            OR NEW.submitted_branch_snapshot IS DISTINCT FROM coalesce(OLD.submitted_branch_snapshot, OLD.branch_id)
            OR NOT valid_servicing_route(NEW.review_relocation_id, NEW.review_decommission_id, OLD.customer_id, OLD.branch_id, NEW.branch_id) THEN
            RAISE EXCEPTION 'Credit application routing requires a pending application and relocation evidence' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_credit_card_limit_routing() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.limit_review_branch_id IS NOT NULL THEN
            RAISE EXCEPTION 'Credit card cannot start with a relocated review branch' USING ERRCODE = '23514';
        END IF;
    ELSIF (NEW.limit_review_branch_id, NEW.limit_review_relocation_id, NEW.limit_review_decommission_id)
            IS DISTINCT FROM (OLD.limit_review_branch_id, OLD.limit_review_relocation_id, OLD.limit_review_decommission_id)
        AND NOT valid_servicing_route(NEW.limit_review_relocation_id, NEW.limit_review_decommission_id, OLD.customer_id,
            coalesce(OLD.limit_review_branch_id, OLD.issuance_branch_id), NEW.limit_review_branch_id) THEN
        RAISE EXCEPTION 'Credit card review routing requires relocation evidence' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE OR REPLACE FUNCTION guard_credit_limit_request_routing() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
            AND valid_servicing_route(c.limit_review_relocation_id, c.limit_review_decommission_id, OLD.customer_id,
                coalesce(OLD.live_review_branch_id, OLD.submitted_branch_id), NEW.live_review_branch_id)
        ) THEN
            RAISE EXCEPTION 'Credit limit review routing requires relocation evidence' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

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
        IF NEW.review_decommission_id IS DISTINCT FROM OLD.review_decommission_id
            AND NEW.review_decommission_id IS NOT NULL
            AND (to_jsonb(NEW) - ARRAY['review_branch_id', 'review_relocation_id', 'review_decommission_id'])
                = (to_jsonb(OLD) - ARRAY['review_branch_id', 'review_relocation_id', 'review_decommission_id'])
            AND OLD.status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS')
            AND valid_servicing_route(NULL, NEW.review_decommission_id, OLD.customer_id,
                coalesce(OLD.review_branch_id, OLD.branch_id), NEW.review_branch_id) THEN
            RETURN NEW;
        END IF;
        IF NEW.branch_id IS DISTINCT FROM OLD.branch_id OR
            (NEW.review_branch_id, NEW.review_relocation_id, NEW.review_decommission_id) IS DISTINCT FROM (OLD.review_branch_id, OLD.review_relocation_id, OLD.review_decommission_id)
            AND (NEW.status <> OLD.status OR NEW.status NOT IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS')
                OR NOT valid_servicing_route(NEW.review_relocation_id, NULL, OLD.customer_id,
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

CREATE OR REPLACE FUNCTION guard_loan_servicing_update() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.servicing_branch_id IS DISTINCT FROM OLD.servicing_branch_id
        AND NEW.servicing_decommission_id IS DISTINCT FROM OLD.servicing_decommission_id
        AND OLD.status = 'ACTIVE' AND NEW.servicing_version = OLD.servicing_version + 1
        AND (to_jsonb(NEW) - ARRAY['servicing_branch_id', 'servicing_version', 'servicing_decommission_id'])
            = (to_jsonb(OLD) - ARRAY['servicing_branch_id', 'servicing_version', 'servicing_decommission_id'])
        AND valid_servicing_route(NULL, NEW.servicing_decommission_id, OLD.customer_id,
            OLD.servicing_branch_id, NEW.servicing_branch_id) THEN
        RETURN NEW;
    END IF;
    IF OLD.status <> 'ACTIVE'
        OR (to_jsonb(NEW) - ARRAY['outstanding_principal', 'status', 'emi_payment_account_id', 'servicing_version', 'serviced_at', 'closed_at'])
            <> (to_jsonb(OLD) - ARRAY['outstanding_principal', 'status', 'emi_payment_account_id', 'servicing_version', 'serviced_at', 'closed_at'])
        OR NEW.servicing_version <> OLD.servicing_version + 1 OR NEW.serviced_at < OLD.serviced_at
        OR NEW.outstanding_principal > OLD.outstanding_principal THEN
        RAISE EXCEPTION 'Loan terms and terminal state are immutable' USING ERRCODE = '23514';
    END IF;
    IF NEW.emi_payment_account_id <> OLD.emi_payment_account_id THEN
        PERFORM 1 FROM account WHERE id = NEW.emi_payment_account_id AND status = 'ACTIVE' FOR UPDATE;
        IF NOT FOUND OR EXISTS (SELECT FROM account_closure_request WHERE account_id = NEW.emi_payment_account_id
                AND status = 'PENDING' AND valid_till > NEW.serviced_at)
            OR NEW.outstanding_principal <> OLD.outstanding_principal
            OR NOT EXISTS (SELECT FROM loan_mandate_change m WHERE m.loan_id = NEW.id AND m.servicing_version = NEW.servicing_version
                AND m.previous_account_id = OLD.emi_payment_account_id AND m.account_id = NEW.emi_payment_account_id
                AND m.changed_at = NEW.serviced_at AND m.recording_transaction_id = pg_current_xact_id()) THEN
            RAISE EXCEPTION 'An active loan requires an authorized and eligible payment account replacement' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.outstanding_principal = OLD.outstanding_principal
        OR NOT EXISTS (SELECT FROM loan_payment p JOIN financial_transaction f ON f.id = p.financial_transaction_id
            WHERE p.loan_id = NEW.id AND f.status = 'SUCCESS' AND f.transaction_type = 'LOAN_PAYMENT'
                AND f.recording_transaction_id = pg_current_xact_id() AND f.transaction_at = NEW.serviced_at
                AND p.principal = OLD.outstanding_principal - NEW.outstanding_principal) THEN
        RAISE EXCEPTION 'Loan principal changes require the matching repayment' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE FUNCTION guard_decommission_branch_state() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM branch_decommission_reservation r WHERE r.branch_id = OLD.id)
        AND NEW.status <> OLD.status
        AND NOT (NEW.status = 'CLOSED' AND NEW.current_manager_id IS NULL AND EXISTS (
            SELECT FROM branch_decommission d JOIN branch_decommission_settlement s ON s.operation_id = d.id
            WHERE d.source_branch_id = OLD.id AND d.status = 'PROCESSING'
                AND s.recording_transaction_id = pg_current_xact_id()
        )) THEN
        RAISE EXCEPTION 'A reserved branch can close only after its own settlement' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_decommission_branch_state BEFORE UPDATE OF status ON branch
    FOR EACH ROW EXECUTE FUNCTION guard_decommission_branch_state();

CREATE FUNCTION finalize_branch_decommission() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    s branch_decommission_settlement%ROWTYPE;
BEGIN
    SELECT * INTO s FROM branch_decommission_settlement WHERE operation_id = NEW.id;
    IF NOT FOUND OR s.recording_transaction_id <> pg_current_xact_id()
        OR (NEW.funds_return_event_id, NEW.deposit_relocation_event_id) IS DISTINCT FROM (s.funds_event_id, s.deposits_event_id)
        OR NOT EXISTS (SELECT FROM branch WHERE id = NEW.source_branch_id AND status = 'CLOSED' AND current_manager_id IS NULL)
        OR NOT EXISTS (SELECT FROM branch WHERE id = NEW.destination_branch_id AND status = 'ACTIVE')
        OR EXISTS (SELECT FROM branch_manager_assignment WHERE branch_id = NEW.source_branch_id AND status = 'ACTIVE')
        OR EXISTS (SELECT FROM loan WHERE servicing_branch_id = NEW.source_branch_id AND status = 'ACTIVE')
        OR EXISTS (SELECT FROM loan_application WHERE coalesce(review_branch_id, branch_id) = NEW.source_branch_id
            AND status IN ('PENDING_REVIEW', 'OFFER_PENDING', 'ACCEPTED_AWAITING_FUNDS')
            AND coalesce(offer_valid_till, valid_till) > s.settled_at)
        OR EXISTS (SELECT FROM credit_card_application WHERE branch_id = NEW.source_branch_id
            AND status = 'APPLICATION' AND valid_till > s.settled_at)
        OR EXISTS (SELECT FROM credit_card WHERE coalesce(limit_review_branch_id, issuance_branch_id) = NEW.source_branch_id
            AND status <> 'CLOSED')
        OR EXISTS (SELECT FROM branch_funding_request WHERE branch_id = NEW.source_branch_id AND status = 'PENDING') THEN
        RAISE EXCEPTION 'Branch decommission requires completed settlement and migrated live servicing' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER finalize_branch_decommission BEFORE UPDATE OF status ON branch_decommission
    FOR EACH ROW WHEN (NEW.status = 'COMPLETED') EXECUTE FUNCTION finalize_branch_decommission();

CREATE FUNCTION guard_closed_consolidation_balance() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (SELECT FROM branch_decommission WHERE source_branch_id = NEW.branch_id AND status = 'COMPLETED') THEN
        RAISE EXCEPTION 'A decommissioned branch cannot receive new balance movements' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_closed_consolidation_balance BEFORE UPDATE OF balance ON ledger_account
    FOR EACH ROW WHEN (OLD.balance IS DISTINCT FROM NEW.balance AND NEW.branch_id IS NOT NULL)
    EXECUTE FUNCTION guard_closed_consolidation_balance();


CREATE FUNCTION require_completed_decommission_settlement() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT FROM branch_decommission d WHERE d.id = NEW.operation_id AND d.status = 'COMPLETED') THEN
        RAISE EXCEPTION 'Branch settlement must commit with permanent branch closure' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER require_completed_decommission_settlement AFTER INSERT ON branch_decommission_settlement
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_completed_decommission_settlement();

CREATE OR REPLACE FUNCTION prevent_new_decommission_source_work() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    first_branch UUID;
    second_branch UUID;
BEGIN
    IF TG_TABLE_NAME = 'branch_transfer_request' THEN
        first_branch := NEW.source_branch_id;
        second_branch := NEW.destination_branch_id;
    ELSE
        first_branch := NEW.branch_id;
    END IF;
    PERFORM id FROM branch WHERE id IN (first_branch, second_branch) ORDER BY id FOR SHARE;
    IF EXISTS (SELECT FROM branch_decommission_reservation
            WHERE branch_id IN (first_branch, second_branch) AND is_source)
        OR EXISTS (SELECT FROM branch_decommission
            WHERE source_branch_id IN (first_branch, second_branch) AND status = 'COMPLETED') THEN
        RAISE EXCEPTION 'A branch is reserved or closed for decommissioning' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;
