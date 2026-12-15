CREATE TABLE debit_card (
    id UUID PRIMARY KEY,
    account_id UUID NOT NULL REFERENCES account (id),
    number_ciphertext BYTEA NOT NULL,
    number_fingerprint BYTEA NOT NULL,
    last_four VARCHAR(4) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    status VARCHAR(24) NOT NULL,
    activated_at TIMESTAMPTZ,
    pin_hash TEXT,
    pin_revision UUID,
    online_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    international_enabled BOOLEAN NOT NULL DEFAULT FALSE,
    domestic_transaction_limit NUMERIC NOT NULL,
    domestic_monthly_limit NUMERIC NOT NULL,
    international_transaction_limit NUMERIC NOT NULL,
    international_monthly_limit NUMERIC NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    version BIGINT NOT NULL DEFAULT 0,

    CONSTRAINT uk_debit_card_number_fingerprint UNIQUE (number_fingerprint),
    CONSTRAINT chk_debit_card_number CHECK (
        octet_length(number_ciphertext) = 45 AND octet_length(number_fingerprint) = 32
        AND last_four COLLATE "C" ~ '^[0-9]{4}$'
    ),
    CONSTRAINT chk_debit_card_status CHECK (
        status IN ('ISSUED', 'ACTIVE', 'BLOCKED', 'REPLACED', 'EXPIRED', 'CLOSED', 'PERMANENTLY_UNUSABLE')
        AND (status <> 'ISSUED' OR activated_at IS NULL)
        AND (status NOT IN ('ACTIVE', 'BLOCKED') OR activated_at IS NOT NULL)
    ),
    CONSTRAINT chk_debit_card_pin CHECK (
        (pin_hash IS NULL) = (pin_revision IS NULL)
        AND (pin_hash IS NULL OR starts_with(pin_hash, '$argon2id$'))
    ),
    CONSTRAINT chk_debit_card_limits CHECK (
        domestic_transaction_limit BETWEEN 0 AND domestic_monthly_limit
        AND domestic_monthly_limit <= 99999999999999999.99
        AND international_transaction_limit BETWEEN 0 AND international_monthly_limit
        AND international_monthly_limit <= 99999999999999999.99
        AND domestic_transaction_limit = trunc(domestic_transaction_limit, 2)
        AND domestic_monthly_limit = trunc(domestic_monthly_limit, 2)
        AND international_transaction_limit = trunc(international_transaction_limit, 2)
        AND international_monthly_limit = trunc(international_monthly_limit, 2)
    ),
    CONSTRAINT chk_debit_card_times CHECK (
        isfinite(created_at) AND isfinite(updated_at) AND isfinite(expires_at)
        AND expires_at > created_at AND updated_at >= created_at
        AND (activated_at IS NULL OR (
            isfinite(activated_at) AND activated_at BETWEEN created_at AND updated_at AND activated_at < expires_at
        ))
        AND version >= 0
    )
);

CREATE UNIQUE INDEX uk_debit_card_current_account ON debit_card (account_id)
    WHERE status NOT IN ('REPLACED', 'EXPIRED', 'CLOSED', 'PERMANENTLY_UNUSABLE');
CREATE INDEX ix_debit_card_account_history ON debit_card (account_id, created_at DESC, id);

CREATE FUNCTION guard_debit_card_identity() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.account_id, NEW.created_at) IS DISTINCT FROM (OLD.id, OLD.account_id, OLD.created_at) THEN
        RAISE EXCEPTION 'Debit card identity is immutable' USING ERRCODE = '23514';
    END IF;
    IF OLD.status IN ('REPLACED', 'EXPIRED', 'CLOSED', 'PERMANENTLY_UNUSABLE')
        AND NEW.status IS DISTINCT FROM OLD.status THEN
        RAISE EXCEPTION 'Terminal debit card status is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER immutable_debit_card_identity
    BEFORE UPDATE ON debit_card FOR EACH ROW EXECUTE FUNCTION guard_debit_card_identity();

ALTER TABLE bank_configuration
    ADD COLUMN debit_card_policy JSONB,
    ADD COLUMN configuration_version BIGINT NOT NULL DEFAULT 0,
    ADD CONSTRAINT chk_configuration_version CHECK (configuration_version >= 0),
    ADD CONSTRAINT chk_debit_card_policy_object CHECK (jsonb_typeof(debit_card_policy) = 'object');

CREATE TABLE configuration_history (
    version BIGINT PRIMARY KEY CHECK (version > 0),
    setting_key VARCHAR(80) NOT NULL,
    actor_id UUID NOT NULL REFERENCES user_account (id),
    previous_value JSONB,
    value JSONB NOT NULL,
    reason VARCHAR(500) NOT NULL CHECK (length(trim(reason)) > 0),
    changed_at TIMESTAMPTZ NOT NULL
);
