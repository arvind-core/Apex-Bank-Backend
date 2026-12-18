ALTER TABLE configuration_history
    ALTER COLUMN actor_id DROP NOT NULL,
    ADD CONSTRAINT chk_configuration_history_actor CHECK (
        actor_id IS NOT NULL OR setting_key = 'trustScorePolicy' AND previous_value IS NULL
    );

CREATE UNIQUE INDEX uk_trust_score_policy_activation ON configuration_history (setting_key)
    WHERE setting_key = 'trustScorePolicy' AND actor_id IS NULL;

ALTER TABLE bank_configuration
    ADD COLUMN trust_score_policy JSONB,
    ADD CONSTRAINT chk_trust_score_policy_object CHECK (jsonb_typeof(trust_score_policy) = 'object');

-- Publish the defaults at migration time, including in installations awaiting local bank setup.
INSERT INTO configuration_history (version, setting_key, value, reason, changed_at)
SELECT greatest(
    coalesce((SELECT configuration_version FROM bank_configuration WHERE id = 1), 0),
    coalesce((SELECT max(version) FROM configuration_history), 0)
) + 1, 'trustScorePolicy',
    '{"statementPaidInFull":1,"statementMinimumMet":0,"statementMinimumMissed":-5,
      "installmentPaidOnTime":1,"installmentMissed":-5,"loanPaidOffCleanly":2}'::jsonb,
    'Simulation defaults activated by schema migration', statement_timestamp();

UPDATE bank_configuration c
SET trust_score_policy = h.value, configuration_version = h.version,
    updated_at = greatest(c.updated_at, h.changed_at)
FROM configuration_history h
WHERE c.id = 1 AND h.setting_key = 'trustScorePolicy' AND h.actor_id IS NULL;

ALTER TABLE bank_configuration ALTER COLUMN trust_score_policy SET NOT NULL;

CREATE FUNCTION initialize_trust_score_policy() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    SELECT value, greatest(version, NEW.configuration_version)
    INTO STRICT NEW.trust_score_policy, NEW.configuration_version
    FROM configuration_history WHERE setting_key = 'trustScorePolicy'
    ORDER BY version DESC LIMIT 1;
    RETURN NEW;
END;
$$;

CREATE TRIGGER initialize_trust_score_policy BEFORE INSERT ON bank_configuration
    FOR EACH ROW EXECUTE FUNCTION initialize_trust_score_policy();

CREATE FUNCTION reject_trust_score_history_mutation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Trust Score history is append-only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER immutable_trust_score_policy_history BEFORE UPDATE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'trustScorePolicy' OR NEW.setting_key = 'trustScorePolicy')
    EXECUTE FUNCTION reject_trust_score_history_mutation();
CREATE TRIGGER permanent_trust_score_policy_history BEFORE DELETE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'trustScorePolicy')
    EXECUTE FUNCTION reject_trust_score_history_mutation();
CREATE TRIGGER prevent_configuration_history_truncate BEFORE TRUNCATE ON configuration_history
    FOR EACH STATEMENT EXECUTE FUNCTION reject_trust_score_history_mutation();

ALTER TABLE trust_score_history
    ADD COLUMN source_type VARCHAR(32),
    ADD COLUMN source_id UUID,
    ADD COLUMN outcome_family VARCHAR(32),
    ADD COLUMN effective_at TIMESTAMPTZ,
    ADD COLUMN weight INTEGER,
    ADD COLUMN policy_version BIGINT REFERENCES configuration_history (version),
    ADD CONSTRAINT chk_trust_score_decision CHECK (
        num_nonnulls(source_type, source_id, outcome_family, effective_at, weight, policy_version) IN (0, 6)
        AND (source_type IS NULL OR (
            previous_score IS NOT NULL
            AND isfinite(effective_at) AND effective_at <= created_at
            AND source_type = 'CREDIT_CARD_BILLING_CYCLE' AND outcome_family = 'STATEMENT_REPAYMENT'
            AND CASE reason
                WHEN 'STATEMENT_PAID_IN_FULL' THEN weight BETWEEN 0 AND 100
                WHEN 'STATEMENT_MINIMUM_MET' THEN weight BETWEEN 0 AND 100
                WHEN 'STATEMENT_MINIMUM_MISSED' THEN weight BETWEEN -100 AND 0
                ELSE false
            END
            AND new_score = greatest(1, least(100, previous_score + weight))
        ))
    );

CREATE UNIQUE INDEX uk_trust_score_decision_source ON trust_score_history (source_type, source_id, outcome_family)
    WHERE source_type IS NOT NULL;

CREATE TRIGGER immutable_trust_score_history BEFORE UPDATE OR DELETE ON trust_score_history
    FOR EACH ROW
    EXECUTE FUNCTION reject_trust_score_history_mutation();
CREATE TRIGGER prevent_trust_score_history_truncate BEFORE TRUNCATE ON trust_score_history
    FOR EACH STATEMENT EXECUTE FUNCTION reject_trust_score_history_mutation();
