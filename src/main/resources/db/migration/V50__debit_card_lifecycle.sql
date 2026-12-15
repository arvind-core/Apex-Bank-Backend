ALTER TABLE debit_card
    ADD COLUMN replaces_card_id UUID,
    ADD COLUMN permanent_block_reason VARCHAR(8),
    ADD CONSTRAINT uk_debit_card_single_successor UNIQUE (replaces_card_id),
    ADD CONSTRAINT fk_debit_card_replacement_account FOREIGN KEY (replaces_card_id, account_id)
        REFERENCES debit_card (id, account_id),
    ADD CONSTRAINT chk_debit_card_replacement CHECK (replaces_card_id IS DISTINCT FROM id),
    ADD CONSTRAINT chk_debit_card_permanent_reason CHECK (
        permanent_block_reason IS NULL OR
        (status = 'PERMANENTLY_UNUSABLE' AND permanent_block_reason IN ('LOST', 'STOLEN'))
    );

CREATE INDEX ix_debit_card_due_expiry ON debit_card (expires_at, id)
    WHERE status IN ('ISSUED', 'ACTIVE', 'BLOCKED');

CREATE FUNCTION guard_debit_card_replacement_identity() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.replaces_card_id IS DISTINCT FROM OLD.replaces_card_id)
        OR (OLD.status = 'PERMANENTLY_UNUSABLE'
            AND NEW.permanent_block_reason IS DISTINCT FROM OLD.permanent_block_reason) THEN
        RAISE EXCEPTION 'Debit card lifecycle history is immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER immutable_debit_card_replacement_identity
    BEFORE UPDATE ON debit_card FOR EACH ROW EXECUTE FUNCTION guard_debit_card_replacement_identity();
