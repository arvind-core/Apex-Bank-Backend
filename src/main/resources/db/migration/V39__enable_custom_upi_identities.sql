ALTER TABLE bank_configuration
    ADD COLUMN max_custom_upis_per_account INTEGER NOT NULL DEFAULT 3 CHECK (max_custom_upis_per_account > 0);

ALTER TABLE upi
    ADD COLUMN custom_primary BOOLEAN NOT NULL DEFAULT FALSE,
    DROP CONSTRAINT chk_upi_default_phone_mapping,
    DROP CONSTRAINT chk_upi_address_format,
    ADD CONSTRAINT chk_upi_mapping CHECK (
        (type = 'DEFAULT_PHONE' AND NOT custom_primary AND (
            (status = 'RESERVED' AND account_id IS NULL)
            OR (status = 'ACTIVE' AND account_id IS NOT NULL)
        ))
        OR (type = 'CUSTOM' AND status = 'ACTIVE' AND account_id IS NOT NULL)
    ),
    ADD CONSTRAINT chk_upi_address_format CHECK (
        length(split_part(upi_address, '@', 2)) BETWEEN 1 AND 63
        AND (
            (type = 'DEFAULT_PHONE' AND upi_address COLLATE "C" ~ '^[6789][0-9]{9}@[a-z0-9]+([.-][a-z0-9]+)*$')
            OR (type = 'CUSTOM'
                AND upi_address COLLATE "C" ~ '^[a-z0-9][a-z0-9._-]{2,29}@[a-z0-9]+([.-][a-z0-9]+)*$'
                AND upi_address COLLATE "C" !~ '^[0-9]{8,12}@')
        )
    );

CREATE INDEX idx_upi_account ON upi (account_id) WHERE account_id IS NOT NULL;
CREATE UNIQUE INDEX uk_upi_custom_primary_account ON upi (account_id) WHERE custom_primary;

CREATE FUNCTION guard_custom_upi_identity() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.customer_id, NEW.upi_address, NEW.type, NEW.created_at, NEW.account_id)
        IS DISTINCT FROM (OLD.id, OLD.customer_id, OLD.upi_address, OLD.type, OLD.created_at, OLD.account_id) THEN
        RAISE EXCEPTION 'UPI identity and custom account mapping are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER protect_custom_upi_identity BEFORE UPDATE ON upi
    FOR EACH ROW WHEN (OLD.type = 'CUSTOM' OR NEW.type = 'CUSTOM')
    EXECUTE FUNCTION guard_custom_upi_identity();
