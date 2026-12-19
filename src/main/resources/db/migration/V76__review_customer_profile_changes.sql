ALTER TABLE customer_profile_change_request DROP CONSTRAINT chk_profile_change_status;
ALTER TABLE customer_profile_change_request
    ADD COLUMN review_manager_id UUID,
    ADD COLUMN review_assignment_id UUID,
    ADD COLUMN decided_at TIMESTAMPTZ,
    ADD COLUMN decision_reason VARCHAR(500) CHECK (decision_reason ~ '[^[:space:]]' AND decision_reason !~ '[[:cntrl:]]'),
    ADD COLUMN review_relocation_id UUID REFERENCES account_branch_relocation (id),
    ADD COLUMN review_decommission_id UUID REFERENCES branch_decommission (id),
    ADD FOREIGN KEY (review_assignment_id, branch_id, review_manager_id)
        REFERENCES branch_manager_assignment (id, branch_id, manager_id),
    ADD CHECK (num_nonnulls(review_relocation_id, review_decommission_id) <= 1),
    ADD CHECK (decided_at IS NULL OR isfinite(decided_at) AND decided_at >= created_at AND decided_at < valid_till),
    ADD CHECK (CASE status
        WHEN 'PENDING' THEN review_manager_id IS NULL AND review_assignment_id IS NULL
            AND decided_at IS NULL AND decision_reason IS NULL
        WHEN 'APPROVED' THEN review_manager_id IS NOT NULL AND review_assignment_id IS NOT NULL AND decided_at IS NOT NULL
        WHEN 'REJECTED' THEN review_manager_id IS NOT NULL AND review_assignment_id IS NOT NULL
            AND decided_at IS NOT NULL AND decision_reason IS NOT NULL
        ELSE FALSE
    END);

CREATE INDEX ix_profile_change_branch_created ON customer_profile_change_request (branch_id, created_at DESC, id DESC);
CREATE INDEX ix_profile_change_branch_pending ON customer_profile_change_request (branch_id, valid_till, id)
    WHERE status = 'PENDING';

CREATE TRIGGER protect_profile_change_submission_branch BEFORE INSERT ON customer_profile_change_request
    FOR EACH ROW EXECUTE FUNCTION prevent_new_decommission_source_work();

CREATE FUNCTION guard_profile_change_review() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'PENDING' OR num_nonnulls(NEW.review_relocation_id, NEW.review_decommission_id) <> 0
            OR NOT EXISTS (SELECT FROM configuration_history h WHERE h.version = NEW.validity_policy_version
                AND h.setting_key = 'profileChangeValidityPolicy'
                AND extract(epoch FROM NEW.valid_till - NEW.created_at) =
                    (h.value->>'validityDays')::integer * 86400) THEN
            RAISE EXCEPTION 'Profile change must start pending with a frozen policy' USING ERRCODE = '23514';
        END IF;
    ELSIF TG_OP = 'DELETE' THEN
        IF OLD.status <> 'PENDING' THEN
            RAISE EXCEPTION 'Profile change decisions are retained' USING ERRCODE = '23514';
        END IF;
    ELSE
        IF OLD.status <> 'PENDING' OR
            (NEW.id, NEW.customer_id, NEW.validity_policy_version, NEW.created_at, NEW.valid_till,
                NEW.proposed_changes, NEW.original_values, NEW.reason) IS DISTINCT FROM
            (OLD.id, OLD.customer_id, OLD.validity_policy_version, OLD.created_at, OLD.valid_till,
                OLD.proposed_changes, OLD.original_values, OLD.reason) THEN
            RAISE EXCEPTION 'Profile change submissions and decisions are immutable' USING ERRCODE = '23514';
        END IF;
        IF (NEW.branch_id, NEW.review_relocation_id, NEW.review_decommission_id)
            IS DISTINCT FROM (OLD.branch_id, OLD.review_relocation_id, OLD.review_decommission_id) THEN
            IF NEW.status <> 'PENDING' OR NEW.branch_id = OLD.branch_id OR NOT valid_servicing_route(
                    NEW.review_relocation_id, NEW.review_decommission_id, OLD.customer_id, OLD.branch_id, NEW.branch_id) THEN
                RAISE EXCEPTION 'Profile change routing requires relocation evidence' USING ERRCODE = '23514';
            END IF;
        END IF;
        IF NEW.status <> OLD.status AND NOT EXISTS (
            SELECT FROM branch_manager_assignment a JOIN branch b ON b.id = a.branch_id
            WHERE (a.id, a.branch_id, a.manager_id) = (NEW.review_assignment_id, NEW.branch_id, NEW.review_manager_id)
                AND a.status = 'ACTIVE' AND b.status = 'ACTIVE' AND b.current_manager_id = a.manager_id
        ) THEN
            RAISE EXCEPTION 'Profile change requires the current branch assignment' USING ERRCODE = '23514';
        END IF;
    END IF;
    IF TG_OP = 'DELETE' THEN
        RETURN OLD;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER protect_profile_change_review BEFORE INSERT OR UPDATE OR DELETE ON customer_profile_change_request
    FOR EACH ROW EXECUTE FUNCTION guard_profile_change_review();

CREATE FUNCTION require_routed_profile_changes_at_decommission() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF EXISTS (
        SELECT FROM customer_profile_change_request r JOIN branch_decommission_settlement s ON s.operation_id = NEW.id
        WHERE r.branch_id = NEW.source_branch_id AND r.status = 'PENDING' AND r.valid_till > s.settled_at
    ) THEN
        RAISE EXCEPTION 'Branch decommission requires migrated profile reviews' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER require_routed_profile_changes_at_decommission BEFORE UPDATE OF status ON branch_decommission
    FOR EACH ROW WHEN (NEW.status = 'COMPLETED') EXECUTE FUNCTION require_routed_profile_changes_at_decommission();
