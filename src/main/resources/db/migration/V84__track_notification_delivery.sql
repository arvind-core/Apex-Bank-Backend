ALTER TABLE customer
    ADD COLUMN notification_email_revision UUID NOT NULL DEFAULT gen_random_uuid(),
    ADD COLUMN notification_telegram_revision UUID NOT NULL DEFAULT gen_random_uuid();

ALTER TABLE employee
    ADD COLUMN notification_email_revision UUID NOT NULL DEFAULT gen_random_uuid();

CREATE FUNCTION rotate_notification_email_revision() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    NEW.notification_email_revision := CASE WHEN OLD.email IS DISTINCT FROM NEW.email
        THEN gen_random_uuid() ELSE OLD.notification_email_revision END;
    RETURN NEW;
END;
$$;

CREATE FUNCTION rotate_notification_telegram_revision() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    NEW.notification_telegram_revision := CASE WHEN OLD.telegram_chat_id IS DISTINCT FROM NEW.telegram_chat_id
        THEN gen_random_uuid() ELSE OLD.notification_telegram_revision END;
    RETURN NEW;
END;
$$;

CREATE TRIGGER customer_notification_email_revision BEFORE UPDATE ON customer
    FOR EACH ROW EXECUTE FUNCTION rotate_notification_email_revision();
CREATE TRIGGER employee_notification_email_revision BEFORE UPDATE ON employee
    FOR EACH ROW EXECUTE FUNCTION rotate_notification_email_revision();
CREATE TRIGGER customer_notification_telegram_revision BEFORE UPDATE ON customer
    FOR EACH ROW EXECUTE FUNCTION rotate_notification_telegram_revision();

CREATE TABLE notification_delivery (
    id UUID PRIMARY KEY,
    notification_id UUID NOT NULL REFERENCES notification (id) ON DELETE CASCADE,
    channel VARCHAR(8) NOT NULL CHECK (channel IN ('EMAIL', 'TELEGRAM')),
    destination_revision UUID NOT NULL,
    status VARCHAR(12) NOT NULL DEFAULT 'READY'
        CHECK (status IN ('READY', 'PUBLISHING', 'QUEUED', 'SENDING', 'SENT', 'FAILED', 'SUPPRESSED')),
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count BETWEEN 0 AND 3),
    publication_count INTEGER NOT NULL DEFAULT 0 CHECK (publication_count BETWEEN 0 AND 5),
    acceptance_uncertain BOOLEAN NOT NULL DEFAULT false,
    last_attempt_at TIMESTAMPTZ,
    sent_at TIMESTAMPTZ,
    due_at TIMESTAMPTZ NOT NULL,
    lease_owner UUID,
    failure_code VARCHAR(32) CHECK (failure_code IN ('PUBLICATION_UNCONFIRMED', 'ACCEPTANCE_UNKNOWN',
        'LEASE_EXPIRED', 'RETRIES_EXHAUSTED', 'PROVIDER_BUSY', 'NO_LONGER_ELIGIBLE')),
    UNIQUE (notification_id, channel),
    CHECK ((lease_owner IS NOT NULL) = (status IN ('PUBLISHING', 'QUEUED', 'SENDING'))),
    CHECK ((sent_at IS NOT NULL) = (status = 'SENT')),
    CHECK ((last_attempt_at IS NOT NULL) = (attempt_count > 0))
);

CREATE INDEX ix_notification_delivery_due ON notification_delivery (channel, due_at, id)
    WHERE status IN ('READY', 'PUBLISHING', 'QUEUED', 'SENDING');

CREATE TABLE notification_cleanup_schedule (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    last_completed_at TIMESTAMPTZ
);
INSERT INTO notification_cleanup_schedule (id) VALUES (1);
