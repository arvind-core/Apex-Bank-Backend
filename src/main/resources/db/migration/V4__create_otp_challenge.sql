
CREATE TABLE otp_challenge (
                               id UUID NOT NULL,
                               challenge_reference UUID NOT NULL,
                               user_account_id UUID,
                               purpose VARCHAR(64) NOT NULL,
                               target_email VARCHAR(254),
                               context_payload JSONB,
                               code_hash TEXT NOT NULL,
                               status VARCHAR(32) NOT NULL,
                               verified_at TIMESTAMPTZ,
                               consumed_at TIMESTAMPTZ,
                               expires_at TIMESTAMPTZ NOT NULL,
                               attempt_count INTEGER NOT NULL,
                               request_fingerprint TEXT,
                               idempotency_key TEXT,
                               created_at TIMESTAMPTZ NOT NULL,
                               updated_at TIMESTAMPTZ NOT NULL,

                               CONSTRAINT pk_otp_challenge
                                   PRIMARY KEY (id),

                               CONSTRAINT uk_otp_challenge_reference
                                   UNIQUE (challenge_reference),

                               CONSTRAINT fk_otp_challenge_user_account
                                   FOREIGN KEY (user_account_id)
                                       REFERENCES user_account (id),

                               CONSTRAINT chk_otp_challenge_purpose
                                   CHECK (
                                       purpose IN (
                                                   'REGISTER_CUSTOMER',
                                                   'FORGOT_USER_ID',
                                                   'FORGOT_PASSWORD',
                                                   'LOGIN',
                                                   'CHANGE_PASSWORD',
                                                   'CUSTOMER_PHONE_NUMBER_CHANGE',
                                                   'CUSTOMER_EMAIL_CHANGE_CURRENT',
                                                   'CUSTOMER_EMAIL_CHANGE_NEW',
                                                   'UPI_TRANSFER',
                                                   'TELEGRAM_UNLINK'
                                           )
                                       ),

                               CONSTRAINT chk_otp_challenge_status
                                   CHECK (
                                       status IN (
                                                  'PENDING',
                                                  'VERIFIED',
                                                  'CONSUMED'
                                           )
                                       ),

                               CONSTRAINT chk_otp_challenge_user_context
                                   CHECK (
                                       (
                                           purpose = 'REGISTER_CUSTOMER'
                                               AND user_account_id IS NULL
                                           )
                                           OR
                                       (
                                           purpose <> 'REGISTER_CUSTOMER'
                                               AND (
                                               user_account_id IS NOT NULL
                                                   OR purpose IN (
                                                                  'FORGOT_USER_ID',
                                                                  'FORGOT_PASSWORD'
                                                   )
                                               )
                                           )
                                       ),

                               CONSTRAINT chk_otp_challenge_target_email
                                   CHECK (
                                       (
                                           target_email IS NOT NULL
                                               AND target_email ~ '[^[:space:]]'
                                           )
                                           OR
                                       (
                                           target_email IS NULL
                                               AND user_account_id IS NULL
                                               AND purpose IN (
                                                               'FORGOT_USER_ID',
                                                               'FORGOT_PASSWORD'
                                               )
                                           )
                                       ),

                               CONSTRAINT chk_otp_challenge_code_hash_not_blank
                                   CHECK (
                                       code_hash ~ '[^[:space:]]'
),

    CONSTRAINT chk_otp_challenge_attempt_count
        CHECK (
            attempt_count >= 0
        ),

    CONSTRAINT chk_otp_challenge_state_timestamps
        CHECK (
            (
                status = 'PENDING'
                AND verified_at IS NULL
                AND consumed_at IS NULL
            )
            OR
            (
                status = 'VERIFIED'
                AND verified_at IS NOT NULL
                AND consumed_at IS NULL
            )
            OR
            (
                status = 'CONSUMED'
                AND verified_at IS NOT NULL
                AND consumed_at IS NOT NULL
            )
        ),

    CONSTRAINT chk_otp_challenge_timestamp_order
        CHECK (
            expires_at > created_at
            AND updated_at >= created_at
            AND (
                verified_at IS NULL
                OR (
                    verified_at >= created_at
                    AND verified_at <= updated_at
                    AND verified_at < expires_at
                )
            )
            AND (
                consumed_at IS NULL
                OR (
                    verified_at IS NOT NULL
                    AND consumed_at >= verified_at
                    AND consumed_at <= updated_at
                    AND consumed_at < expires_at
                )
            )
        ),

    CONSTRAINT chk_otp_challenge_synthetic_state
        CHECK (
            user_account_id IS NOT NULL
            OR purpose NOT IN (
                'FORGOT_USER_ID',
                'FORGOT_PASSWORD'
            )
            OR status = 'PENDING'
        ),

    CONSTRAINT chk_otp_challenge_context_payload
        CHECK (
            context_payload IS NULL
            OR jsonb_typeof(context_payload) = 'object'
        ),

    CONSTRAINT chk_otp_challenge_registration_context
        CHECK (
            purpose <> 'REGISTER_CUSTOMER'
            OR (
                status IN ('PENDING', 'VERIFIED')
                AND context_payload IS NOT NULL
            )
            OR (
                status = 'CONSUMED'
                AND context_payload IS NULL
            )
        ),

    CONSTRAINT chk_otp_challenge_request_fingerprint
        CHECK (
            request_fingerprint IS NULL
            OR request_fingerprint ~ '[^[:space:]]'
        ),

    CONSTRAINT chk_otp_challenge_idempotency_key
        CHECK (
            idempotency_key IS NULL
            OR idempotency_key ~ '[^[:space:]]'
        )
);

CREATE INDEX idx_otp_challenge_user_purpose_created_at
    ON otp_challenge (user_account_id, purpose, created_at);

CREATE INDEX idx_otp_challenge_expires_at
    ON otp_challenge (expires_at);
