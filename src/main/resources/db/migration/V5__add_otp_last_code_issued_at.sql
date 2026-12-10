ALTER TABLE otp_challenge
    ADD COLUMN last_code_issued_at TIMESTAMPTZ;

UPDATE otp_challenge
SET last_code_issued_at = created_at;

ALTER TABLE otp_challenge
    ALTER COLUMN last_code_issued_at SET NOT NULL;

ALTER TABLE otp_challenge
    ADD CONSTRAINT chk_otp_challenge_code_issuance_timestamps
        CHECK (
            last_code_issued_at >= created_at
                AND last_code_issued_at <= updated_at
                AND last_code_issued_at < expires_at
                AND (
                verified_at IS NULL
                    OR last_code_issued_at <= verified_at
                )
            );