ALTER TABLE audit_log
    ADD COLUMN communication_type VARCHAR(48),
    ADD COLUMN communication_audience VARCHAR(32),
    ADD COLUMN communication_subject UUID,
    ADD COLUMN communication_reference UUID,
    ADD COLUMN communication_transaction_id XID8,
    ADD CONSTRAINT chk_audit_communication CHECK (
        (communication_type IS NULL AND communication_audience IS NULL AND communication_subject IS NULL
            AND communication_reference IS NULL AND communication_transaction_id IS NULL)
        OR (communication_type IS NOT NULL AND communication_audience IS NOT NULL
            AND communication_reference IS NOT NULL AND communication_transaction_id IS NOT NULL
            AND communication_audience IN ('USER', 'CUSTOMER', 'ADMINS_AND_BRANCH_MANAGER')
            AND communication_subject IS NOT NULL
            AND (communication_audience <> 'ADMINS_AND_BRANCH_MANAGER' OR branch_id IS NOT NULL))
    );

CREATE FUNCTION mark_audit_communication_transaction() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'INSERT' THEN
        RAISE EXCEPTION 'Recorded communication outcomes are immutable' USING ERRCODE = '23514';
    END IF;
    NEW.communication_transaction_id := pg_current_xact_id();
    RETURN NEW;
END;
$$;

CREATE TRIGGER mark_audit_communication_transaction BEFORE INSERT ON audit_log
    FOR EACH ROW WHEN (NEW.communication_type IS NOT NULL) EXECUTE FUNCTION mark_audit_communication_transaction();
CREATE TRIGGER guard_audit_communication BEFORE UPDATE ON audit_log
    FOR EACH ROW WHEN (OLD.communication_type IS NOT NULL OR NEW.communication_type IS NOT NULL)
    EXECUTE FUNCTION mark_audit_communication_transaction();

CREATE TRIGGER retain_audit_communication BEFORE DELETE ON audit_log
    FOR EACH ROW WHEN (OLD.communication_type IS NOT NULL) EXECUTE FUNCTION mark_audit_communication_transaction();

CREATE INDEX ix_active_admin_notification_audience ON user_account (id) WHERE role = 'ADMIN' AND status = 'ACTIVE';

CREATE INDEX ix_audit_communication_cursor ON audit_log (communication_transaction_id, id)
    WHERE communication_transaction_id IS NOT NULL;

CREATE INDEX ix_financial_communication_cursor ON financial_transaction (recording_transaction_id, id)
    WHERE transaction_type IN ('ACCOUNT_TRANSFER', 'DEBIT_CARD_PURCHASE', 'CREDIT_CARD_PURCHASE', 'CREDIT_CARD_PAYMENT', 'LOAN_PAYMENT');

CREATE TABLE notification_reconciliation_cursor (
    source VARCHAR(16) PRIMARY KEY CHECK (source IN ('AUDIT', 'FINANCIAL')),
    recording_transaction_id XID8 NOT NULL,
    event_id UUID NOT NULL
);
INSERT INTO notification_reconciliation_cursor (source, recording_transaction_id, event_id)
VALUES ('AUDIT', pg_current_xact_id(), '00000000-0000-0000-0000-000000000000'),
       ('FINANCIAL', pg_current_xact_id(), '00000000-0000-0000-0000-000000000000');
