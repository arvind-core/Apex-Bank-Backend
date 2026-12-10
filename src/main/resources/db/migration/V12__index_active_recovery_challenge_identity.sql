CREATE INDEX idx_otp_challenge_active_recovery_identity
    ON otp_challenge (purpose, (context_payload ->> 'recoveryIdentityDigest'), expires_at)
    WHERE status IN ('PENDING', 'VERIFIED')
      AND (context_payload ->> 'recoveryIdentityDigest') IS NOT NULL;
