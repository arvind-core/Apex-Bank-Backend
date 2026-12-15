
-- Scheduled-payment creation policies.
-- No production defaults: creation requires explicitly configured values.

ALTER TABLE bank_configuration
    ADD COLUMN scheduled_payment_min_lead_seconds INTEGER
        CHECK (scheduled_payment_min_lead_seconds > 0),
    ADD COLUMN scheduled_payment_max_lead_seconds INTEGER
        CHECK (scheduled_payment_max_lead_seconds > 0),
    ADD COLUMN scheduled_payment_max_amount NUMERIC,
    ADD COLUMN scheduled_payment_max_count INTEGER
        CHECK (scheduled_payment_max_count > 0),

    ADD CONSTRAINT chk_scheduled_payment_lead_range CHECK (
        scheduled_payment_min_lead_seconds
            <= scheduled_payment_max_lead_seconds
    ),

    ADD CONSTRAINT chk_scheduled_payment_max_amount CHECK (
        scheduled_payment_max_amount
            BETWEEN 0.01 AND 99999999999999999.99
        AND scheduled_payment_max_amount
            = trunc(scheduled_payment_max_amount, 2)
    );


CREATE TABLE scheduled_payment (
    id UUID PRIMARY KEY,
    source_user_account_id UUID NOT NULL REFERENCES user_account (id),
    source_customer_id UUID NOT NULL,
    source_account_id UUID NOT NULL,
    source_upi_id UUID,
    source_upi_identity UUID NOT NULL,
    source_upi_snapshot VARCHAR(94) NOT NULL CHECK (btrim(source_upi_snapshot) <> ''),
    receiver_customer_id UUID NOT NULL,
    receiver_account_id UUID NOT NULL,
    receiver_upi_id UUID,
    receiver_upi_identity UUID NOT NULL,
    receiver_upi_snapshot VARCHAR(94) NOT NULL CHECK (btrim(receiver_upi_snapshot) <> ''),
    receiver_phone_snapshot VARCHAR(10)
        CHECK (receiver_phone_snapshot COLLATE "C" ~ '^[6789][0-9]{9}$'),

    amount NUMERIC(19,2) NOT NULL
        CHECK (amount > 0 AND amount <> 'NaN'::numeric),

    authorized_fee NUMERIC(19,2) NOT NULL
        CHECK (
            authorized_fee >= 0
            AND authorized_fee <> 'NaN'::numeric
        ),

    remark VARCHAR(500)
        CHECK (remark IS NULL OR btrim(remark) <> ''),

    pin_revision UUID NOT NULL,

    auth_revision BIGINT NOT NULL
        CHECK (auth_revision > 0),

    otp_authorized BOOLEAN NOT NULL,

    scheduled_at TIMESTAMPTZ NOT NULL,
    execution_deadline TIMESTAMPTZ NOT NULL,

    status VARCHAR(16) NOT NULL,

    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT fk_scheduled_payment_source_account
        FOREIGN KEY (source_account_id, source_customer_id)
        REFERENCES account (id, customer_id),

    CONSTRAINT fk_scheduled_payment_receiver_account
        FOREIGN KEY (receiver_account_id, receiver_customer_id)
        REFERENCES account (id, customer_id),

    CONSTRAINT fk_scheduled_payment_source_upi
        FOREIGN KEY (source_upi_id, source_customer_id)
        REFERENCES upi (id, customer_id)
        ON DELETE SET NULL (source_upi_id),

    CONSTRAINT fk_scheduled_payment_receiver_upi
        FOREIGN KEY (receiver_upi_id, receiver_customer_id)
        REFERENCES upi (id, customer_id)
        ON DELETE SET NULL (receiver_upi_id),

    CONSTRAINT chk_scheduled_payment_distinct_accounts
        CHECK (source_account_id <> receiver_account_id),

    CONSTRAINT chk_scheduled_payment_source_identity
        CHECK (
            source_upi_id IS NULL
            OR source_upi_id = source_upi_identity
        ),

    CONSTRAINT chk_scheduled_payment_receiver_identity
        CHECK (
            receiver_upi_id IS NULL
            OR receiver_upi_id = receiver_upi_identity
        ),

    CONSTRAINT chk_scheduled_payment_status
        CHECK (
            status IN (
                'SCHEDULED',
                'PROCESSING',
                'SUCCESS',
                'FAILED'
            )
        ),

    CONSTRAINT chk_scheduled_payment_timestamps
        CHECK (
            isfinite(created_at)
            AND isfinite(updated_at)
            AND isfinite(scheduled_at)
            AND isfinite(execution_deadline)
            AND updated_at >= created_at
            AND scheduled_at > created_at
            AND execution_deadline =
                scheduled_at + INTERVAL '10 minutes'
        )
);


CREATE INDEX idx_scheduled_payment_customer ON scheduled_payment (source_customer_id, scheduled_at, id);
CREATE INDEX idx_scheduled_payment_source_account ON scheduled_payment (source_account_id, scheduled_at, id);
CREATE INDEX idx_scheduled_payment_receiver_account ON scheduled_payment (receiver_account_id, scheduled_at);
CREATE INDEX idx_scheduled_payment_outstanding ON scheduled_payment (source_customer_id, execution_deadline)
    WHERE status IN ('SCHEDULED', 'PROCESSING');
CREATE INDEX idx_scheduled_payment_source_upi ON scheduled_payment (source_upi_id) WHERE source_upi_id IS NOT NULL;
CREATE INDEX idx_scheduled_payment_receiver_upi ON scheduled_payment (receiver_upi_id) WHERE receiver_upi_id IS NOT NULL;
CREATE INDEX idx_scheduled_payment_due ON scheduled_payment (scheduled_at, id) WHERE status = 'SCHEDULED';
CREATE INDEX idx_scheduled_payment_deadline ON scheduled_payment (execution_deadline, id) WHERE status = 'SCHEDULED';

CREATE FUNCTION guard_scheduled_payment_instruction() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        IF NEW.status <> 'SCHEDULED' OR NEW.source_upi_id IS NULL OR NEW.receiver_upi_id IS NULL THEN
            RAISE EXCEPTION 'Invalid initial scheduled payment state' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;
    IF (to_jsonb(NEW) - ARRAY['source_upi_id', 'receiver_upi_id', 'status', 'updated_at'])
            IS DISTINCT FROM (to_jsonb(OLD) - ARRAY['source_upi_id', 'receiver_upi_id', 'status', 'updated_at'])
        OR (NEW.source_upi_id IS NOT NULL AND NEW.source_upi_id IS DISTINCT FROM OLD.source_upi_id)
        OR (NEW.receiver_upi_id IS NOT NULL AND NEW.receiver_upi_id IS DISTINCT FROM OLD.receiver_upi_id)
        OR NEW.updated_at < OLD.updated_at
        OR (NEW.status <> OLD.status AND NOT (
            (OLD.status = 'SCHEDULED' AND NEW.status = 'PROCESSING')
            OR (OLD.status = 'PROCESSING' AND NEW.status IN ('SUCCESS', 'FAILED'))
        ))
    THEN
        RAISE EXCEPTION 'Invalid scheduled payment update' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_scheduled_payment_instruction
    BEFORE INSERT OR UPDATE ON scheduled_payment
    FOR EACH ROW EXECUTE FUNCTION guard_scheduled_payment_instruction();
