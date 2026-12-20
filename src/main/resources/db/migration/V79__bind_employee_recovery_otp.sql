ALTER TABLE otp_challenge DROP CONSTRAINT chk_otp_challenge_purpose,
    DROP CONSTRAINT chk_otp_challenge_user_context,
    DROP CONSTRAINT chk_otp_challenge_target_email,
    DROP CONSTRAINT chk_otp_challenge_synthetic_state;
ALTER TABLE otp_challenge ADD CONSTRAINT chk_otp_challenge_purpose CHECK (
    purpose IN ('REGISTER_CUSTOMER', 'FORGOT_USER_ID', 'FORGOT_PASSWORD',
        'EMPLOYEE_FORGOT_USER_ID', 'EMPLOYEE_FORGOT_PASSWORD', 'LOGIN',
        'CHANGE_PASSWORD', 'CUSTOMER_PHONE_NUMBER_CHANGE', 'CUSTOMER_EMAIL_CHANGE_CURRENT',
        'CUSTOMER_EMAIL_CHANGE_NEW', 'UPI_TRANSFER', 'TELEGRAM_UNLINK', 'ADMIN_CREATE_MANAGER', 'ADMIN_CREATE_ADMIN',
        'ADMIN_REISSUE_INVITATION', 'EMPLOYEE_CHANGE_PASSWORD', 'CUSTOMER_ACCOUNT_SUSPENSION',
        'CUSTOMER_ACCOUNT_REACTIVATION', 'CUSTOMER_TRANSFER_AUTHORIZATION',
        'CUSTOMER_BENEFICIARY_CREATION', 'CUSTOMER_UPI_PIN_MANAGEMENT', 'CUSTOMER_DEBIT_CARD_ACTIVATION',
        'CUSTOMER_DEBIT_CARD_PIN_MANAGEMENT', 'CUSTOMER_DEBIT_CARD_SERVICING',
        'CUSTOMER_CREDIT_CARD_ACTIVATION', 'CUSTOMER_CREDIT_CARD_PIN', 'CUSTOMER_CREDIT_CARD_CONTROLS',
        'CUSTOMER_CREDIT_CARD_BLOCK', 'CUSTOMER_CREDIT_CARD_UNBLOCK', 'CUSTOMER_CREDIT_CARD_PURCHASE',
        'CUSTOMER_CREDIT_CARD_LIMIT', 'CUSTOMER_CREDIT_CARD_AUTOPAY', 'CUSTOMER_CREDIT_CARD_REPAYMENT',
        'CUSTOMER_CREDIT_CARD_CREDIT_SETTLEMENT', 'CUSTOMER_LOAN_MANDATE', 'CUSTOMER_LOAN_OFFER_ACCEPTANCE',
        'CUSTOMER_LOAN_PAYMENT_ACCOUNT', 'CUSTOMER_LOAN_EMI_PAYMENT', 'CUSTOMER_LOAN_EARLY_CLOSURE')
);

ALTER TABLE otp_challenge
    ADD CONSTRAINT chk_otp_challenge_user_context CHECK (
        (purpose = 'REGISTER_CUSTOMER' AND user_account_id IS NULL)
        OR (purpose <> 'REGISTER_CUSTOMER' AND (user_account_id IS NOT NULL
            OR purpose IN ('FORGOT_USER_ID', 'FORGOT_PASSWORD', 'EMPLOYEE_FORGOT_USER_ID', 'EMPLOYEE_FORGOT_PASSWORD')))
    ),
    ADD CONSTRAINT chk_otp_challenge_target_email CHECK (
        (target_email IS NOT NULL AND target_email ~ '[^[:space:]]')
        OR (target_email IS NULL AND user_account_id IS NULL AND purpose IN (
            'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'EMPLOYEE_FORGOT_USER_ID', 'EMPLOYEE_FORGOT_PASSWORD'))
    ),
    ADD CONSTRAINT chk_otp_challenge_synthetic_state CHECK (
        user_account_id IS NOT NULL OR status = 'PENDING' OR purpose NOT IN (
            'FORGOT_USER_ID', 'FORGOT_PASSWORD', 'EMPLOYEE_FORGOT_USER_ID', 'EMPLOYEE_FORGOT_PASSWORD')
    ),
    ADD CONSTRAINT chk_otp_employee_recovery_binding CHECK (
        purpose NOT IN ('EMPLOYEE_FORGOT_USER_ID', 'EMPLOYEE_FORGOT_PASSWORD') OR (
            context_payload->>'recoveryIdentityDigest' ~ '^[0-9a-f]{64}$'
            AND context_payload->>'recoveryRateLimitDigest' ~ '^[0-9a-f]{64}$'
            AND request_fingerprint IS NULL AND idempotency_key IS NULL
            AND ((user_account_id IS NULL AND target_email IS NULL
                    AND NOT (context_payload ?| ARRAY['recoveryBindingVersion', 'employeeId', 'role', 'authRevision']))
                OR (user_account_id IS NOT NULL AND target_email IS NOT NULL
                    AND context_payload->'recoveryBindingVersion' = '1'::jsonb
                    AND context_payload->>'employeeId' ~ '^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$'
                    AND context_payload->>'role' IN ('MANAGER', 'ADMIN')
                    AND jsonb_typeof(context_payload->'authRevision') = 'number'
                    AND context_payload->>'authRevision' ~ '^[1-9][0-9]*$'))
        ) IS TRUE
    );
