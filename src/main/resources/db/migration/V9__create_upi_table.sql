CREATE TABLE upi
(
    id          UUID        NOT NULL,
    customer_id UUID        NOT NULL,
    upi_address TEXT        NOT NULL,
    type        VARCHAR(32) NOT NULL,
    status      VARCHAR(32) NOT NULL,
    account_id  UUID,
    created_at  TIMESTAMPTZ NOT NULL,
    updated_at  TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_upi
        PRIMARY KEY (id),

    CONSTRAINT fk_upi_customer
        FOREIGN KEY (customer_id)
            REFERENCES customer (id),

    CONSTRAINT uk_upi_address
        UNIQUE (upi_address),

    CONSTRAINT chk_upi_reserved_default_state
        CHECK (
            type = 'DEFAULT_PHONE'
                AND status = 'RESERVED'
                AND account_id IS NULL
            ),

    CONSTRAINT chk_upi_address_format
        CHECK (
            LENGTH(upi_address) BETWEEN 12 AND 74
                AND upi_address COLLATE "C"
            ~ '^[6789][0-9]{9}@[a-z0-9]+([.-][a-z0-9]+)*$'
),

    CONSTRAINT chk_upi_timestamp_order
        CHECK (
            isfinite(created_at)
                AND isfinite(updated_at)
                AND updated_at >= created_at
            )
);

CREATE UNIQUE INDEX uk_upi_default_phone_customer
    ON upi (customer_id)
    WHERE type = 'DEFAULT_PHONE';