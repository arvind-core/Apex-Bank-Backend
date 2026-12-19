ALTER TABLE configuration_history DROP CONSTRAINT chk_configuration_history_actor;
ALTER TABLE configuration_history ADD CONSTRAINT chk_configuration_history_actor CHECK (
    actor_id IS NOT NULL OR setting_key IN ('trustScorePolicy', 'loanValidityPolicy', 'branchTransferValidityPolicy')
        AND previous_value IS NULL
);

CREATE UNIQUE INDEX uk_branch_transfer_policy_activation ON configuration_history (setting_key)
    WHERE setting_key = 'branchTransferValidityPolicy' AND actor_id IS NULL;

ALTER TABLE bank_configuration ADD COLUMN branch_transfer_validity_policy JSONB;
INSERT INTO configuration_history (version, setting_key, value, reason, changed_at)
SELECT greatest(
    coalesce((SELECT configuration_version FROM bank_configuration WHERE id = 1), 0),
    coalesce((SELECT max(version) FROM configuration_history), 0)
) + 1, 'branchTransferValidityPolicy', '{"validityDays":14}'::jsonb,
    'Simulation default activated by schema migration', statement_timestamp();

UPDATE bank_configuration c
SET branch_transfer_validity_policy = h.value, configuration_version = h.version,
    updated_at = greatest(c.updated_at, h.changed_at)
FROM configuration_history h
WHERE c.id = 1 AND h.setting_key = 'branchTransferValidityPolicy' AND h.actor_id IS NULL;

ALTER TABLE bank_configuration ALTER COLUMN branch_transfer_validity_policy SET NOT NULL;
ALTER TABLE bank_configuration ADD CONSTRAINT chk_branch_transfer_validity_policy CHECK (
    jsonb_typeof(branch_transfer_validity_policy) = 'object'
    AND branch_transfer_validity_policy ? 'validityDays'
    AND branch_transfer_validity_policy - 'validityDays' = '{}'::jsonb
    AND jsonb_typeof(branch_transfer_validity_policy->'validityDays') = 'number'
    AND branch_transfer_validity_policy->>'validityDays' ~ '^([1-9]|[1-8][0-9]|90)$'
);

CREATE FUNCTION initialize_branch_transfer_policy() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    SELECT value, greatest(version, NEW.configuration_version)
    INTO STRICT NEW.branch_transfer_validity_policy, NEW.configuration_version
    FROM configuration_history WHERE setting_key = 'branchTransferValidityPolicy'
    ORDER BY version DESC LIMIT 1;
    RETURN NEW;
END;
$$;

CREATE TRIGGER initialize_transfer_validity_policy BEFORE INSERT ON bank_configuration
    FOR EACH ROW EXECUTE FUNCTION initialize_branch_transfer_policy();

CREATE FUNCTION reject_branch_transfer_policy_history_mutation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Branch transfer validity history is append-only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER immutable_branch_transfer_policy_history BEFORE UPDATE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'branchTransferValidityPolicy' OR NEW.setting_key = 'branchTransferValidityPolicy')
    EXECUTE FUNCTION reject_branch_transfer_policy_history_mutation();
CREATE TRIGGER permanent_branch_transfer_policy_history BEFORE DELETE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'branchTransferValidityPolicy')
    EXECUTE FUNCTION reject_branch_transfer_policy_history_mutation();

ALTER TABLE branch_manager_assignment
    ADD CONSTRAINT uk_branch_assignment_identity UNIQUE (id, branch_id, manager_id);

CREATE TABLE branch_transfer_request (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    source_branch_id UUID NOT NULL REFERENCES branch (id),
    destination_branch_id UUID NOT NULL REFERENCES branch (id),
    validity_policy_version BIGINT NOT NULL REFERENCES configuration_history (version),
    reason VARCHAR(500),
    status VARCHAR(40) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    valid_till TIMESTAMPTZ NOT NULL,
    source_manager_id UUID,
    source_assignment_id UUID,
    source_reviewed_at TIMESTAMPTZ,
    source_review_reason VARCHAR(500),
    destination_manager_id UUID,
    destination_assignment_id UUID,
    destination_reviewed_at TIMESTAMPTZ,
    destination_review_reason VARCHAR(500),
    scheduled_at TIMESTAMPTZ,
    resolved_at TIMESTAMPTZ,
    outcome VARCHAR(48),
    FOREIGN KEY (account_id, customer_id) REFERENCES account (id, customer_id),
    FOREIGN KEY (source_assignment_id, source_branch_id, source_manager_id)
        REFERENCES branch_manager_assignment (id, branch_id, manager_id),
    FOREIGN KEY (destination_assignment_id, destination_branch_id, destination_manager_id)
        REFERENCES branch_manager_assignment (id, branch_id, manager_id),
    CHECK (source_branch_id <> destination_branch_id),
    CHECK (isfinite(created_at) AND isfinite(valid_till) AND valid_till > created_at),
    CHECK (reason IS NULL OR reason ~ '[^[:space:]]' AND reason !~ '[[:cntrl:]]'),
    CHECK (source_review_reason IS NULL OR source_review_reason ~ '[^[:space:]]' AND source_review_reason !~ '[[:cntrl:]]'),
    CHECK (destination_review_reason IS NULL OR destination_review_reason ~ '[^[:space:]]'
        AND destination_review_reason !~ '[[:cntrl:]]'),
    CHECK ((source_reviewed_at IS NULL AND source_manager_id IS NULL AND source_assignment_id IS NULL
                AND source_review_reason IS NULL)
        OR (source_reviewed_at IS NOT NULL AND source_manager_id IS NOT NULL AND source_assignment_id IS NOT NULL
                AND source_reviewed_at >= created_at AND source_reviewed_at < valid_till)),
    CHECK ((destination_reviewed_at IS NULL AND destination_manager_id IS NULL AND destination_assignment_id IS NULL
                AND destination_review_reason IS NULL)
        OR (destination_reviewed_at IS NOT NULL AND destination_manager_id IS NOT NULL AND destination_assignment_id IS NOT NULL
                AND source_reviewed_at IS NOT NULL AND destination_reviewed_at >= source_reviewed_at AND destination_reviewed_at < valid_till)),
    CHECK (scheduled_at IS NULL OR (isfinite(scheduled_at) AND scheduled_at > destination_reviewed_at
        AND (scheduled_at AT TIME ZONE 'Asia/Kolkata')::time = TIME '02:00')),
    CHECK ((resolved_at IS NULL) = (outcome IS NULL)),
    CHECK (resolved_at IS NULL OR (isfinite(resolved_at) AND resolved_at >= created_at
        AND resolved_at >= coalesce(destination_reviewed_at, source_reviewed_at, created_at))),
    CHECK (CASE status
        WHEN 'PENDING_CURRENT_BRANCH_APPROVAL' THEN source_reviewed_at IS NULL AND scheduled_at IS NULL AND resolved_at IS NULL
        WHEN 'PENDING_DESTINATION_BRANCH_APPROVAL' THEN source_reviewed_at IS NOT NULL
            AND destination_reviewed_at IS NULL AND scheduled_at IS NULL AND resolved_at IS NULL
        WHEN 'CANCELLED' THEN destination_reviewed_at IS NULL AND scheduled_at IS NULL
            AND resolved_at IS NOT NULL AND resolved_at < valid_till AND outcome = 'CANCELLED_BY_CUSTOMER'
        WHEN 'REJECTED' THEN source_reviewed_at IS NOT NULL AND scheduled_at IS NULL AND resolved_at IS NOT NULL AND (
            outcome = 'SOURCE_REJECTED' AND destination_reviewed_at IS NULL
                AND resolved_at = source_reviewed_at AND source_review_reason IS NOT NULL
            OR outcome = 'DESTINATION_REJECTED' AND destination_reviewed_at IS NOT NULL
                AND resolved_at = destination_reviewed_at AND destination_review_reason IS NOT NULL)
        WHEN 'SCHEDULED' THEN destination_reviewed_at IS NOT NULL AND source_manager_id <> destination_manager_id
            AND scheduled_at IS NOT NULL AND resolved_at IS NULL
        WHEN 'PROCESSING' THEN destination_reviewed_at IS NOT NULL AND source_manager_id <> destination_manager_id
            AND scheduled_at IS NOT NULL AND resolved_at IS NULL
        WHEN 'COMPLETED' THEN destination_reviewed_at IS NOT NULL AND source_manager_id <> destination_manager_id
            AND scheduled_at IS NOT NULL AND resolved_at IS NOT NULL AND resolved_at >= scheduled_at AND outcome = 'RELOCATED'
        WHEN 'FAILED' THEN destination_reviewed_at IS NOT NULL AND source_manager_id <> destination_manager_id
            AND scheduled_at IS NOT NULL AND resolved_at IS NOT NULL AND resolved_at >= scheduled_at AND outcome = 'INELIGIBLE'
        ELSE false END)
);

CREATE UNIQUE INDEX uk_account_open_branch_transfer ON branch_transfer_request (account_id)
    WHERE status IN ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL', 'SCHEDULED', 'PROCESSING');
CREATE INDEX ix_branch_transfer_owner ON branch_transfer_request (customer_id, created_at DESC, id);
CREATE INDEX ix_branch_transfer_source_queue ON branch_transfer_request (source_branch_id, created_at DESC, id)
    WHERE status = 'PENDING_CURRENT_BRANCH_APPROVAL';
CREATE INDEX ix_branch_transfer_destination_queue ON branch_transfer_request (destination_branch_id, created_at DESC, id)
    WHERE status = 'PENDING_DESTINATION_BRANCH_APPROVAL';
CREATE INDEX ix_branch_transfer_expiry ON branch_transfer_request (valid_till, id)
    WHERE status IN ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL');

CREATE FUNCTION guard_branch_transfer_request() RETURNS TRIGGER LANGUAGE plpgsql AS $$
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
            ELSE false END)
        OR (NEW.status = 'CANCELLED' AND NEW.source_reviewed_at IS DISTINCT FROM OLD.source_reviewed_at) THEN
        RAISE EXCEPTION 'Invalid branch transfer state transition' USING ERRCODE = '23514';
    END IF;
    IF OLD.source_reviewed_at IS NULL AND NEW.source_reviewed_at IS NOT NULL THEN
        reviewer_assignment := NEW.source_assignment_id;
    ELSIF NEW.destination_reviewed_at IS NOT NULL THEN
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

CREATE TRIGGER guard_branch_transfer_request BEFORE INSERT OR UPDATE OR DELETE ON branch_transfer_request
    FOR EACH ROW EXECUTE FUNCTION guard_branch_transfer_request();

CREATE FUNCTION guard_closure_against_branch_transfer() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF (TG_OP = 'INSERT' AND NEW.status = 'PENDING')
        OR (TG_OP = 'UPDATE' AND NEW.status = 'APPROVED' AND OLD.status <> 'APPROVED') THEN
        PERFORM id FROM account WHERE id = NEW.account_id FOR UPDATE;
        IF EXISTS (SELECT FROM branch_transfer_request WHERE account_id = NEW.account_id
            AND status IN ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL', 'SCHEDULED', 'PROCESSING')) THEN
            RAISE EXCEPTION 'An open transfer prevents account closure' USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_closure_against_branch_transfer BEFORE INSERT OR UPDATE OF status ON account_closure_request
    FOR EACH ROW EXECUTE FUNCTION guard_closure_against_branch_transfer();
