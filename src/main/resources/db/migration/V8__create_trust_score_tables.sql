ALTER TABLE bank_configuration
    ADD COLUMN initial_trust_score INTEGER,

    ADD CONSTRAINT chk_bank_configuration_initial_trust_score
        CHECK (
            initial_trust_score IS NULL
            OR initial_trust_score BETWEEN 1 AND 100
        );

CREATE TABLE trust_score
(
    id            UUID        NOT NULL,
    customer_id   UUID        NOT NULL,
    current_score INTEGER     NOT NULL,
    created_at    TIMESTAMPTZ NOT NULL,
    updated_at    TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_trust_score
        PRIMARY KEY (id),

    CONSTRAINT fk_trust_score_customer
        FOREIGN KEY (customer_id)
            REFERENCES customer (id),

    CONSTRAINT uk_trust_score_customer_id
        UNIQUE (customer_id),

    CONSTRAINT chk_trust_score_current_score
        CHECK (current_score BETWEEN 1 AND 100),

    CONSTRAINT chk_trust_score_timestamp_order
        CHECK (
            isfinite(created_at)
                AND isfinite(updated_at)
                AND updated_at >= created_at
            )
);

CREATE TABLE trust_score_history
(
    id             UUID         NOT NULL,
    trust_score_id UUID         NOT NULL,
    previous_score INTEGER,
    new_score      INTEGER      NOT NULL,
    reason         VARCHAR(100) NOT NULL,
    created_at     TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_trust_score_history
        PRIMARY KEY (id),

    CONSTRAINT fk_trust_score_history_trust_score
        FOREIGN KEY (trust_score_id)
            REFERENCES trust_score (id),

    CONSTRAINT chk_trust_score_history_previous_score
        CHECK (
            previous_score IS NULL
                OR previous_score BETWEEN 1 AND 100
            ),

    CONSTRAINT chk_trust_score_history_new_score
        CHECK (new_score BETWEEN 1 AND 100),

    CONSTRAINT chk_trust_score_history_reason_not_blank
        CHECK (reason ~ '[^[:space:]]'),

    CONSTRAINT chk_trust_score_history_created_at
        CHECK (isfinite(created_at))
);

CREATE INDEX idx_trust_score_history_score_created_at
    ON trust_score_history (
                            trust_score_id,
                            created_at DESC,
                            id DESC
        );

CREATE UNIQUE INDEX uk_trust_score_history_initialization
    ON trust_score_history (trust_score_id)
    WHERE previous_score IS NULL;