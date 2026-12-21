ALTER TABLE notification_delivery DROP CONSTRAINT notification_delivery_failure_code_check;
ALTER TABLE notification_delivery ADD CONSTRAINT notification_delivery_failure_code_check
    CHECK (failure_code IN ('PUBLICATION_UNCONFIRMED', 'ACCEPTANCE_UNKNOWN', 'LEASE_EXPIRED',
        'RETRIES_EXHAUSTED', 'PROVIDER_BUSY', 'NO_LONGER_ELIGIBLE', 'PROVIDER_REJECTED', 'PROVIDER_THROTTLED'));
