ALTER TABLE configuration_history DROP CONSTRAINT chk_configuration_history_actor;
ALTER TABLE configuration_history ADD CONSTRAINT chk_configuration_history_actor CHECK (
    actor_id IS NOT NULL OR setting_key IN (
        'trustScorePolicy', 'loanValidityPolicy', 'branchTransferValidityPolicy', 'branchFundingPolicy',
        'profileChangeValidityPolicy'
    ) AND previous_value IS NULL
);

CREATE UNIQUE INDEX uk_profile_change_policy_activation ON configuration_history (setting_key)
    WHERE setting_key = 'profileChangeValidityPolicy' AND actor_id IS NULL;

CREATE FUNCTION valid_profile_change_policy(policy JSONB) RETURNS BOOLEAN
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT jsonb_typeof(policy) = 'object'
        AND policy ? 'validityDays' AND policy - 'validityDays' = '{}'::jsonb
        AND jsonb_typeof(policy->'validityDays') = 'number'
        AND policy->>'validityDays' ~ '^([1-9]|[1-8][0-9]|90)$';
$$;

ALTER TABLE configuration_history ADD CHECK (
    setting_key <> 'profileChangeValidityPolicy' OR valid_profile_change_policy(value)
);

ALTER TABLE bank_configuration ADD COLUMN profile_change_validity_policy JSONB;
INSERT INTO configuration_history (version, setting_key, value, reason, changed_at)
SELECT greatest(
    coalesce((SELECT configuration_version FROM bank_configuration WHERE id = 1), 0),
    coalesce((SELECT max(version) FROM configuration_history), 0)
) + 1, 'profileChangeValidityPolicy', '{"validityDays":14}'::jsonb,
    'Simulation default activated by schema migration', statement_timestamp();

UPDATE bank_configuration c
SET profile_change_validity_policy = h.value, configuration_version = h.version,
    updated_at = greatest(c.updated_at, h.changed_at)
FROM configuration_history h
WHERE c.id = 1 AND h.setting_key = 'profileChangeValidityPolicy' AND h.actor_id IS NULL;

ALTER TABLE bank_configuration ALTER COLUMN profile_change_validity_policy SET NOT NULL;
ALTER TABLE bank_configuration ADD CHECK (valid_profile_change_policy(profile_change_validity_policy));

CREATE FUNCTION initialize_profile_change_policy() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    SELECT value, greatest(version, NEW.configuration_version)
    INTO STRICT NEW.profile_change_validity_policy, NEW.configuration_version
    FROM configuration_history WHERE setting_key = 'profileChangeValidityPolicy'
    ORDER BY version DESC LIMIT 1;
    RETURN NEW;
END;
$$;

CREATE TRIGGER initialize_profile_change_validity_policy BEFORE INSERT ON bank_configuration
    FOR EACH ROW EXECUTE FUNCTION initialize_profile_change_policy();

CREATE FUNCTION guard_profile_change_policy_history() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Profile change policy history is append-only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER immutable_profile_change_policy_history BEFORE UPDATE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'profileChangeValidityPolicy' OR NEW.setting_key = 'profileChangeValidityPolicy')
    EXECUTE FUNCTION guard_profile_change_policy_history();
CREATE TRIGGER permanent_profile_change_policy_history BEFORE DELETE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'profileChangeValidityPolicy')
    EXECUTE FUNCTION guard_profile_change_policy_history();

CREATE FUNCTION valid_profile_change_fields(changes JSONB) RETURNS BOOLEAN
LANGUAGE sql IMMUTABLE STRICT AS $$
    SELECT jsonb_typeof(changes) = 'object'
        AND changes <> '{}'::jsonb AND changes - ARRAY['fullName', 'address'] = '{}'::jsonb
        AND (NOT changes ? 'fullName'
            OR jsonb_typeof(changes->'fullName') = 'string'
                AND length(changes->>'fullName') BETWEEN 1 AND 150
                AND changes->>'fullName' ~ '[^[:space:]]' AND changes->>'fullName' !~ '[[:cntrl:]]')
        AND (NOT changes ? 'address'
            OR jsonb_typeof(changes->'address') = 'object'
                AND (changes->'address') - ARRAY['line1', 'line2', 'city', 'state', 'postalCode', 'country'] = '{}'::jsonb
                AND NOT EXISTS (
                    SELECT FROM (VALUES ('line1', 255), ('city', 100), ('state', 100), ('postalCode', 32)) f(name, max_length)
                    WHERE jsonb_typeof(changes->'address'->f.name) IS DISTINCT FROM 'string'
                       OR length(changes->'address'->>f.name) NOT BETWEEN 1 AND f.max_length
                       OR changes->'address'->>f.name !~ '[^[:space:]]' OR changes->'address'->>f.name ~ '[[:cntrl:]]'
                )
                AND (changes->'address'->>'line2' IS NULL AND coalesce(jsonb_typeof(changes->'address'->'line2'), 'null') = 'null'
                    OR jsonb_typeof(changes->'address'->'line2') = 'string'
                        AND length(changes->'address'->>'line2') BETWEEN 1 AND 255
                        AND changes->'address'->>'line2' ~ '[^[:space:]]' AND changes->'address'->>'line2' !~ '[[:cntrl:]]')
                AND jsonb_typeof(changes->'address'->'country') = 'string'
                AND (changes->'address'->>'country') COLLATE "C" ~ '^[A-Z]{2}$');
$$;

CREATE TABLE customer_profile_change_request (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customer (id),
    branch_id UUID NOT NULL REFERENCES branch (id),
    validity_policy_version BIGINT NOT NULL REFERENCES configuration_history (version),
    proposed_changes JSONB NOT NULL CHECK (valid_profile_change_fields(proposed_changes) IS TRUE),
    original_values JSONB NOT NULL CHECK (jsonb_typeof(original_values) = 'object'
        AND original_values - ARRAY['fullName', 'address'] = '{}'::jsonb),
    reason VARCHAR(500) NOT NULL CHECK (reason ~ '[^[:space:]]' AND reason !~ '[[:cntrl:]]'),
    created_at TIMESTAMPTZ NOT NULL,
    valid_till TIMESTAMPTZ NOT NULL,
    status VARCHAR(16) NOT NULL CONSTRAINT chk_profile_change_status CHECK (status = 'PENDING'),
    CHECK (isfinite(created_at) AND isfinite(valid_till) AND valid_till > created_at),
    CHECK ((proposed_changes ? 'fullName') = (original_values ? 'fullName')
        AND (proposed_changes ? 'address') = (original_values ? 'address')
        AND proposed_changes <> original_values)
);

CREATE UNIQUE INDEX uk_profile_change_pending_owner ON customer_profile_change_request (customer_id) WHERE status = 'PENDING';
CREATE INDEX ix_profile_change_pending_expiry ON customer_profile_change_request (valid_till, id) WHERE status = 'PENDING';
