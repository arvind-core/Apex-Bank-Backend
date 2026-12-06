CREATE TABLE idempotency_record
(
    id                               UUID         NOT NULL,
    user_account_id                  UUID,
    registration_challenge_reference UUID,
    operation_type                   VARCHAR(64)  NOT NULL,
    idempotency_key_digest           VARCHAR(64)  NOT NULL,
    request_fingerprint              VARCHAR(64)  NOT NULL,
    status                           VARCHAR(32)  NOT NULL,
    result_reference                 UUID,
    created_at                       TIMESTAMPTZ  NOT NULL,
    updated_at                       TIMESTAMPTZ  NOT NULL,
    expires_at                       TIMESTAMPTZ  NOT NULL,

    CONSTRAINT pk_idempotency_record
        PRIMARY KEY (id),

    CONSTRAINT fk_idempotency_record_user_account
        FOREIGN KEY (user_account_id)
            REFERENCES user_account (id),

    CONSTRAINT uk_idempotency_record_scope
        UNIQUE NULLS NOT DISTINCT (
            user_account_id,
            registration_challenge_reference,
            operation_type,
            idempotency_key_digest
            ),

    CONSTRAINT chk_idempotency_record_ownership
        CHECK (
            (
                user_account_id IS NOT NULL
                    AND registration_challenge_reference IS NULL
                    AND operation_type <> 'REGISTRATION_COMPLETION'
                )
                OR
            (
                user_account_id IS NULL
                    AND registration_challenge_reference IS NOT NULL
                    AND operation_type = 'REGISTRATION_COMPLETION'
                )
            ),

    CONSTRAINT chk_idempotency_record_operation
        CHECK (
            operation_type COLLATE "C"
            ~ '^[A-Z][A-Z0-9_]{0,63}$'
),

    CONSTRAINT chk_idempotency_record_key_digest
        CHECK (
            idempotency_key_digest COLLATE "C"
                ~ '^[0-9a-f]{64}$'
        ),

    CONSTRAINT chk_idempotency_record_fingerprint
        CHECK (
            request_fingerprint COLLATE "C"
                ~ '^[0-9a-f]{64}$'
        ),

    CONSTRAINT chk_idempotency_record_state
        CHECK (
            (
                status = 'PROCESSING'
                    AND result_reference IS NULL
            )
            OR
            (
                status = 'COMPLETED'
                    AND result_reference IS NOT NULL
            )
        ),

    CONSTRAINT chk_idempotency_record_timestamp_order
        CHECK (
            isfinite(created_at)
                AND isfinite(updated_at)
                AND isfinite(expires_at)
                AND updated_at >= created_at
                AND expires_at > updated_at
        )
);

CREATE INDEX idx_idempotency_record_expires_at
    ON idempotency_record (expires_at);