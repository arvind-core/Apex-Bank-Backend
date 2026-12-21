ALTER TABLE bank_configuration
    ADD COLUMN notification_retention_days INTEGER NOT NULL DEFAULT 10
        CHECK (notification_retention_days BETWEEN 1 AND 365),
    ADD COLUMN notification_cleanup_interval_hours INTEGER NOT NULL DEFAULT 24
        CHECK (notification_cleanup_interval_hours BETWEEN 1 AND 168);

CREATE TABLE notification (
    id UUID PRIMARY KEY,
    event_id UUID NOT NULL,
    recipient_id UUID NOT NULL REFERENCES user_account (id),
    category VARCHAR(16) NOT NULL CHECK (category IN ('SECURITY', 'FINANCIAL', 'GENERAL', 'MARKETING')),
    type VARCHAR(48) NOT NULL CHECK (type ~ '^[A-Z][A-Z0-9_]+$'),
    priority VARCHAR(8) NOT NULL CHECK (priority IN ('LOW', 'NORMAL', 'HIGH')),
    title VARCHAR(100) NOT NULL CHECK (btrim(title) <> ''),
    message VARCHAR(300) NOT NULL CHECK (btrim(message) <> ''),
    deep_link VARCHAR(100) CHECK (
        deep_link IN ('/profile', '/scheduled-payments', '/money-requests', '/accounts', '/loans',
            '/cards', '/admin/branch-funding-requests', '/manager/branch-funding-requests')
        OR deep_link ~ '^/transactions/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
    reference_type VARCHAR(32),
    reference_id UUID,
    branch_id UUID REFERENCES branch (id),
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    read_at TIMESTAMPTZ CHECK (isfinite(read_at) AND read_at >= created_at),
    valid_until TIMESTAMPTZ NOT NULL CHECK (isfinite(valid_until) AND valid_until > created_at),
    CONSTRAINT notification_event_recipient_type UNIQUE (event_id, recipient_id, type),
    CHECK ((reference_type IS NULL) = (reference_id IS NULL)),
    CHECK (type <> 'FUNDING_REQUEST_PENDING' OR
        (reference_type IS NOT DISTINCT FROM 'BRANCH_FUNDING_REQUEST' AND reference_id IS NOT NULL))
);

CREATE INDEX ix_notification_recipient_recent ON notification (recipient_id, created_at DESC, id DESC);
CREATE INDEX ix_notification_recipient_unread ON notification (recipient_id, created_at DESC, id DESC)
    WHERE read_at IS NULL;
CREATE INDEX ix_notification_expiry ON notification (valid_until, id);
