ALTER TABLE account ADD CONSTRAINT uk_account_id_customer UNIQUE (id, customer_id);
CREATE INDEX idx_account_customer_history ON account (customer_id);

ALTER TABLE upi
    DROP CONSTRAINT chk_upi_reserved_default_state,
    ADD CONSTRAINT chk_upi_default_phone_mapping CHECK (
        type = 'DEFAULT_PHONE' AND (
            (status = 'RESERVED' AND account_id IS NULL)
            OR (status = 'ACTIVE' AND account_id IS NOT NULL)
        )
    ),
    ADD CONSTRAINT fk_upi_account_owner FOREIGN KEY (account_id, customer_id)
        REFERENCES account (id, customer_id);

CREATE TABLE account_opening_result (
    financial_transaction_id UUID PRIMARY KEY REFERENCES account_opening_funding (financial_transaction_id),
    primary_for_default_phone_upi BOOLEAN NOT NULL
);

CREATE TRIGGER guard_account_opening_result_recording BEFORE INSERT ON account_opening_result
    FOR EACH ROW EXECUTE FUNCTION guard_financial_effect_insert();
CREATE TRIGGER immutable_account_opening_result BEFORE UPDATE OR DELETE ON account_opening_result
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER permanent_account_opening_result BEFORE TRUNCATE ON account_opening_result
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION validate_account_opening_result() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM account_opening_funding f JOIN upi u ON u.customer_id = f.customer_id
        WHERE f.financial_transaction_id = NEW.financial_transaction_id AND f.account_id IS NOT NULL
            AND u.type = 'DEFAULT_PHONE'
            AND coalesce(u.status = 'ACTIVE' AND u.account_id = f.account_id, FALSE)
                = NEW.primary_for_default_phone_upi
    ) THEN
        RAISE EXCEPTION 'Account opening result requires its original default UPI mapping' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE CONSTRAINT TRIGGER check_account_opening_result AFTER INSERT ON account_opening_result
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION validate_account_opening_result();
