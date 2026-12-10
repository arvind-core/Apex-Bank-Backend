CREATE UNIQUE INDEX uk_otp_challenge_active_customer_email_change
    ON otp_challenge (user_account_id)
    WHERE purpose IN ('CUSTOMER_EMAIL_CHANGE_CURRENT', 'CUSTOMER_EMAIL_CHANGE_NEW')
      AND status IN ('PENDING', 'VERIFIED');
