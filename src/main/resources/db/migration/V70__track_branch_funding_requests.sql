ALTER TABLE configuration_history DROP CONSTRAINT chk_configuration_history_actor;
ALTER TABLE configuration_history ADD CONSTRAINT chk_configuration_history_actor CHECK (
    actor_id IS NOT NULL OR setting_key IN (
        'trustScorePolicy', 'loanValidityPolicy', 'branchTransferValidityPolicy', 'branchFundingPolicy'
    ) AND previous_value IS NULL
);

CREATE UNIQUE INDEX uk_branch_funding_policy_activation ON configuration_history (setting_key)
    WHERE setting_key = 'branchFundingPolicy' AND actor_id IS NULL;

CREATE FUNCTION valid_branch_funding_policy(policy JSONB) RETURNS BOOLEAN
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT CASE WHEN jsonb_typeof(policy) = 'object'
        AND policy ?& ARRAY['minimum', 'maximum']
        AND policy - ARRAY['minimum', 'maximum'] = '{}'::jsonb
        AND jsonb_typeof(policy->'minimum') = 'number'
        AND jsonb_typeof(policy->'maximum') = 'number'
    THEN (policy->>'minimum')::numeric >= 0.01
        AND (policy->>'minimum')::numeric <= (policy->>'maximum')::numeric
        AND (policy->>'maximum')::numeric <= 99999999999999999.99
        AND (policy->>'minimum')::numeric = trunc((policy->>'minimum')::numeric, 2)
        AND (policy->>'maximum')::numeric = trunc((policy->>'maximum')::numeric, 2)
    ELSE false END;
$$;

ALTER TABLE configuration_history ADD CONSTRAINT chk_branch_funding_policy_history
    CHECK (setting_key <> 'branchFundingPolicy' OR valid_branch_funding_policy(value));

ALTER TABLE bank_configuration ADD COLUMN branch_funding_policy JSONB;
INSERT INTO configuration_history (version, setting_key, value, reason, changed_at)
SELECT greatest(
    coalesce((SELECT configuration_version FROM bank_configuration WHERE id = 1), 0),
    coalesce((SELECT max(version) FROM configuration_history), 0)
) + 1, 'branchFundingPolicy', '{"minimum":0.01,"maximum":10000000.00}'::jsonb,
    'Simulation default activated by schema migration', statement_timestamp();

UPDATE bank_configuration c
SET branch_funding_policy = h.value, configuration_version = h.version,
    updated_at = greatest(c.updated_at, h.changed_at)
FROM configuration_history h
WHERE c.id = 1 AND h.setting_key = 'branchFundingPolicy' AND h.actor_id IS NULL;

ALTER TABLE bank_configuration ALTER COLUMN branch_funding_policy SET NOT NULL;
ALTER TABLE bank_configuration ADD CONSTRAINT chk_branch_funding_policy
    CHECK (valid_branch_funding_policy(branch_funding_policy));

CREATE FUNCTION initialize_branch_funding_policy() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    SELECT value, greatest(version, NEW.configuration_version)
    INTO STRICT NEW.branch_funding_policy, NEW.configuration_version
    FROM configuration_history WHERE setting_key = 'branchFundingPolicy'
    ORDER BY version DESC LIMIT 1;
    RETURN NEW;
END;
$$;

CREATE TRIGGER initialize_branch_funding_policy BEFORE INSERT ON bank_configuration
    FOR EACH ROW EXECUTE FUNCTION initialize_branch_funding_policy();

CREATE FUNCTION guard_branch_funding_policy_history() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Branch funding policy history is append-only' USING ERRCODE = '23514';
END;
$$;
CREATE TRIGGER immutable_branch_funding_policy_history BEFORE UPDATE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'branchFundingPolicy' OR NEW.setting_key = 'branchFundingPolicy')
    EXECUTE FUNCTION guard_branch_funding_policy_history();
CREATE TRIGGER permanent_branch_funding_policy_history BEFORE DELETE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'branchFundingPolicy')
    EXECUTE FUNCTION guard_branch_funding_policy_history();

CREATE TABLE branch_funding_request (
    id UUID PRIMARY KEY,
    branch_id UUID NOT NULL REFERENCES branch(id),
    manager_id UUID NOT NULL,
    assignment_id UUID NOT NULL,
    create_key_digest VARCHAR(64) NOT NULL CHECK (create_key_digest ~ '^[0-9a-f]{64}$'),
    request_policy_version BIGINT NOT NULL REFERENCES configuration_history(version),
    requested_amount NUMERIC(19,2) NOT NULL CHECK (requested_amount > 0 AND requested_amount <> 'NaN'::numeric),
    reason VARCHAR(500) CHECK (reason ~ '[^[:space:]]' AND reason !~ '[[:cntrl:]]'),
    status VARCHAR(16) NOT NULL CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED')),
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    decided_by UUID,
    admin_role VARCHAR(32) GENERATED ALWAYS AS ('ADMIN'::VARCHAR(32)) STORED,
    approved_amount NUMERIC(19,2) CHECK (approved_amount > 0 AND approved_amount <> 'NaN'::numeric),
    decision_policy_version BIGINT REFERENCES configuration_history(version),
    decision_reason VARCHAR(500) CHECK (decision_reason ~ '[^[:space:]]' AND decision_reason !~ '[[:cntrl:]]'),
    decided_at TIMESTAMPTZ CHECK (isfinite(decided_at) AND decided_at >= created_at),
    event_id UUID UNIQUE REFERENCES financial_transaction(id),
    UNIQUE (manager_id, create_key_digest),
    FOREIGN KEY (assignment_id, branch_id, manager_id) REFERENCES branch_manager_assignment(id, branch_id, manager_id),
    FOREIGN KEY (decided_by, admin_role) REFERENCES user_account(id, role),
    CHECK (
        (status = 'PENDING' AND decided_by IS NULL AND decided_at IS NULL
            AND decision_reason IS NULL AND approved_amount IS NULL AND decision_policy_version IS NULL AND event_id IS NULL)
        OR (status = 'REJECTED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL
            AND decision_reason IS NOT NULL AND approved_amount IS NULL AND decision_policy_version IS NULL AND event_id IS NULL)
        OR (status = 'APPROVED' AND decided_by IS NOT NULL AND decided_at IS NOT NULL
            AND approved_amount IS NOT NULL AND decision_policy_version IS NOT NULL AND event_id IS NOT NULL)
    )
);

CREATE UNIQUE INDEX uk_branch_funding_pending ON branch_funding_request (branch_id) WHERE status = 'PENDING';
CREATE INDEX ix_branch_funding_history ON branch_funding_request (branch_id, created_at DESC, id DESC);
CREATE INDEX ix_funding_history ON branch_funding_request (created_at DESC, id DESC);
CREATE INDEX ix_funding_status_history ON branch_funding_request (status, created_at DESC, id DESC);

CREATE FUNCTION guard_branch_funding_request() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Branch funding request history is permanent' USING ERRCODE = '23514';
    END IF;

    IF NEW.status <> 'PENDING' OR NOT EXISTS (
        SELECT 1 FROM branch b JOIN branch_manager_assignment a ON a.branch_id = b.id
        WHERE b.id = NEW.branch_id AND b.status = 'ACTIVE' AND b.current_manager_id = NEW.manager_id
          AND a.id = NEW.assignment_id AND a.status = 'ACTIVE' AND a.assigned_at <= NEW.created_at
        FOR SHARE OF b
    ) OR NOT EXISTS (
        SELECT 1 FROM configuration_history h
        WHERE h.version = NEW.request_policy_version AND h.setting_key = 'branchFundingPolicy'
          AND NEW.requested_amount BETWEEN (h.value->>'minimum')::numeric AND (h.value->>'maximum')::numeric
    ) THEN
        RAISE EXCEPTION 'A pending funding request requires an active assignment and valid policy'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_branch_funding_request BEFORE INSERT OR UPDATE OR DELETE ON branch_funding_request
    FOR EACH ROW EXECUTE FUNCTION guard_branch_funding_request();
CREATE TRIGGER prevent_branch_funding_request_truncate BEFORE TRUNCATE ON branch_funding_request
    FOR EACH STATEMENT EXECUTE FUNCTION guard_branch_funding_request();
