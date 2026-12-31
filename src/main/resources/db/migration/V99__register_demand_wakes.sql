-- Each UUID is a single dispatch revision. Leased revisions no longer coalesce
-- with new writers. A queued message never contains an account or job selector.
CREATE TABLE worker_wake (
    id uuid PRIMARY KEY,
    job text NOT NULL,
    due_at timestamptz NOT NULL CHECK (isfinite(due_at)),
    planned_slot timestamptz,
    lease_token uuid,
    lease_until timestamptz,
    continuation int NOT NULL CHECK (continuation BETWEEN 0 AND 64),
    CHECK ((lease_token IS NULL) = (lease_until IS NULL))
);
CREATE UNIQUE INDEX worker_wake_pending ON worker_wake(job, due_at) WHERE lease_token IS NULL;

-- Transaction-local hints only. Multiple flushes and savepoint rollbacks follow
-- PostgreSQL transaction semantics. No background poller or LISTEN connection.
CREATE FUNCTION mark_worker_change() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('apex.dispatch', true) = 'on'
       AND NOT coalesce(TG_TABLE_NAME = ANY(string_to_array(current_setting('apex.changes', true), ',')), false) THEN
        PERFORM set_config('apex.changes', concat_ws(',', nullif(current_setting('apex.changes', true), ''), TG_TABLE_NAME), true);
    END IF;
    RETURN NULL;
END;
$$;

DO $$
DECLARE
    relation_name text;
BEGIN
    FOREACH relation_name IN ARRAY ARRAY[
        'statement_request', 'statement_object', 'statement_resend',
        'idempotency_record', 'employee_invitation', 'otp_challenge', 'recovered_login_id_delivery',
        'bank_configuration', 'money_request', 'payment_quote', 'account_closure_request',
        'customer_profile_change_request', 'branch_transfer_request', 'branch_decommission',
        'account', 'employee', 'profile_photo_object', 'audit_export',
        'debit_card', 'credit_card', 'credit_card_application', 'credit_card_billing_cycle',
        'credit_card_reward_lot', 'card_limit_request', 'loan_application', 'loan_collection_slot',
        'loan_emi', 'scheduled_payment', 'scheduled_payment_sync', 'audit_log',
        'financial_transaction', 'notification', 'notification_delivery', 'telegram_link_challenge',
        'branch_funding_request'
    ] LOOP
        EXECUTE format('CREATE TRIGGER mark_worker_change AFTER INSERT OR UPDATE OR DELETE ON %I
                        FOR EACH ROW EXECUTE FUNCTION mark_worker_change()', relation_name);
    END LOOP;
END;
$$;
