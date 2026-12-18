CREATE TABLE loan_product (
    id UUID PRIMARY KEY,
    code VARCHAR(48) NOT NULL CONSTRAINT uk_loan_product_code UNIQUE CHECK (code ~ '^[A-Z0-9][A-Z0-9_-]{0,47}$'),
    name VARCHAR(120) NOT NULL CHECK (length(btrim(name)) > 0),
    description VARCHAR(1000) NOT NULL,
    active BOOLEAN NOT NULL,
    minimum_amount NUMERIC(19,2) NOT NULL,
    maximum_amount NUMERIC(19,2) NOT NULL,
    annual_interest_rate NUMERIC(6,4) NOT NULL CHECK (annual_interest_rate BETWEEN 0 AND 60),
    minimum_tenure_months INTEGER NOT NULL,
    maximum_tenure_months INTEGER NOT NULL,
    processing_fee_rate NUMERIC(6,4) NOT NULL CHECK (processing_fee_rate BETWEEN 0 AND 10),
    early_closure_fee_rate NUMERIC(6,4) NOT NULL CHECK (early_closure_fee_rate BETWEEN 0 AND 10),
    minimum_age INTEGER NOT NULL,
    maximum_age INTEGER NOT NULL,
    minimum_trust_score INTEGER NOT NULL CHECK (minimum_trust_score BETWEEN 1 AND 100),
    overdue_fee NUMERIC(19,2) NOT NULL CHECK (overdue_fee BETWEEN 0 AND 10000),
    version BIGINT NOT NULL CHECK (version >= 1),
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    CHECK (minimum_amount BETWEEN 1 AND maximum_amount AND maximum_amount <= 10000000),
    CHECK (minimum_tenure_months BETWEEN 1 AND maximum_tenure_months AND maximum_tenure_months <= 360),
    CHECK (minimum_age BETWEEN 18 AND maximum_age AND maximum_age <= 100),
    CHECK (isfinite(created_at) AND isfinite(updated_at) AND updated_at >= created_at)
);

CREATE INDEX ix_loan_product_active_code ON loan_product (active, code);

CREATE TABLE loan_product_version (
    product_id UUID NOT NULL REFERENCES loan_product(id),
    version BIGINT NOT NULL,
    terms JSONB NOT NULL CHECK (jsonb_typeof(terms) = 'object'),
    PRIMARY KEY (product_id, version)
);

CREATE FUNCTION guard_loan_product_version() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'DELETE' THEN
        RAISE EXCEPTION 'Loan products cannot be deleted' USING ERRCODE = '23514';
    END IF;
    IF TG_OP = 'INSERT' THEN
        IF NEW.version <> 1 THEN
            RAISE EXCEPTION 'Loan product must begin at version 1' USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.id <> OLD.id OR NEW.code <> OLD.code OR NEW.created_at <> OLD.created_at
        OR NEW.version <> OLD.version + 1 OR NEW.updated_at < OLD.updated_at THEN
        RAISE EXCEPTION 'Loan product identity and version sequence must be preserved' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_loan_product_version BEFORE INSERT OR UPDATE OR DELETE ON loan_product
    FOR EACH ROW EXECUTE FUNCTION guard_loan_product_version();

CREATE FUNCTION snapshot_loan_product_version() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    INSERT INTO loan_product_version (product_id, version, terms)
    VALUES (NEW.id, NEW.version, to_jsonb(NEW));
    RETURN NEW;
END;
$$;

CREATE TRIGGER snapshot_loan_product_version AFTER INSERT OR UPDATE ON loan_product
    FOR EACH ROW EXECUTE FUNCTION snapshot_loan_product_version();

CREATE FUNCTION reject_loan_product_history_mutation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Loan product history is append-only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER immutable_loan_product_history BEFORE UPDATE OR DELETE ON loan_product_version
    FOR EACH ROW EXECUTE FUNCTION reject_loan_product_history_mutation();
CREATE TRIGGER permanent_loan_product_history BEFORE TRUNCATE ON loan_product_version
    FOR EACH STATEMENT EXECUTE FUNCTION reject_loan_product_history_mutation();
CREATE TRIGGER permanent_loan_products BEFORE TRUNCATE ON loan_product
    FOR EACH STATEMENT EXECUTE FUNCTION reject_loan_product_history_mutation();

ALTER TABLE configuration_history DROP CONSTRAINT chk_configuration_history_actor;
ALTER TABLE configuration_history ADD CONSTRAINT chk_configuration_history_actor CHECK (
    actor_id IS NOT NULL OR setting_key IN ('trustScorePolicy', 'loanValidityPolicy') AND previous_value IS NULL
);

CREATE UNIQUE INDEX uk_loan_validity_policy_activation ON configuration_history (setting_key)
    WHERE setting_key = 'loanValidityPolicy' AND actor_id IS NULL;

ALTER TABLE bank_configuration ADD COLUMN loan_validity_policy JSONB;

INSERT INTO configuration_history (version, setting_key, value, reason, changed_at)
SELECT greatest(
    coalesce((SELECT configuration_version FROM bank_configuration WHERE id = 1), 0),
    coalesce((SELECT max(version) FROM configuration_history), 0)
) + 1, 'loanValidityPolicy', '{"applicationValidityDays":14,"revisedOfferValidityDays":7}'::jsonb,
    'Simulation defaults activated by schema migration', statement_timestamp();

UPDATE bank_configuration c
SET loan_validity_policy = h.value, configuration_version = h.version,
    updated_at = greatest(c.updated_at, h.changed_at)
FROM configuration_history h
WHERE c.id = 1 AND h.setting_key = 'loanValidityPolicy' AND h.actor_id IS NULL;

ALTER TABLE bank_configuration ALTER COLUMN loan_validity_policy SET NOT NULL;
ALTER TABLE bank_configuration ADD CONSTRAINT chk_loan_validity_policy CHECK (
    jsonb_typeof(loan_validity_policy) = 'object'
    AND loan_validity_policy ?& array['applicationValidityDays', 'revisedOfferValidityDays']
    AND (loan_validity_policy - array['applicationValidityDays', 'revisedOfferValidityDays']) = '{}'::jsonb
    AND jsonb_typeof(loan_validity_policy->'applicationValidityDays') = 'number'
    AND jsonb_typeof(loan_validity_policy->'revisedOfferValidityDays') = 'number'
    AND loan_validity_policy->>'applicationValidityDays' ~ '^([1-9]|[1-8][0-9]|90)$'
    AND loan_validity_policy->>'revisedOfferValidityDays' ~ '^([1-9]|[1-8][0-9]|90)$'
);

CREATE FUNCTION initialize_loan_validity_policy() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    SELECT value, greatest(version, NEW.configuration_version)
    INTO STRICT NEW.loan_validity_policy, NEW.configuration_version
    FROM configuration_history WHERE setting_key = 'loanValidityPolicy'
    ORDER BY version DESC LIMIT 1;
    RETURN NEW;
END;
$$;

CREATE TRIGGER initialize_loan_validity_policy BEFORE INSERT ON bank_configuration
    FOR EACH ROW EXECUTE FUNCTION initialize_loan_validity_policy();

CREATE FUNCTION reject_loan_validity_history_mutation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Loan validity policy history is append-only' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER immutable_loan_validity_policy_history BEFORE UPDATE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'loanValidityPolicy' OR NEW.setting_key = 'loanValidityPolicy')
    EXECUTE FUNCTION reject_loan_validity_history_mutation();
CREATE TRIGGER permanent_loan_validity_policy_history BEFORE DELETE ON configuration_history
    FOR EACH ROW WHEN (OLD.setting_key = 'loanValidityPolicy')
    EXECUTE FUNCTION reject_loan_validity_history_mutation();
