ALTER TABLE worker_wake ADD COLUMN immediate boolean NOT NULL DEFAULT false,
    ADD COLUMN exhausted boolean NOT NULL DEFAULT false,
    ADD COLUMN contended boolean NOT NULL DEFAULT false;
DROP INDEX worker_wake_pending;
CREATE UNIQUE INDEX worker_wake_pending ON worker_wake(job, due_at, planned_slot) NULLS NOT DISTINCT
    WHERE lease_token IS NULL AND NOT immediate;
CREATE UNIQUE INDEX worker_wake_immediate ON worker_wake(job, planned_slot) NULLS NOT DISTINCT
    WHERE lease_token IS NULL AND immediate;
CREATE INDEX worker_wake_job_lease ON worker_wake(job, lease_until) WHERE lease_token IS NOT NULL;

-- Enforce coverage for managed transactions, and for all writer connections
-- after the owner enables the database-level apex.require_wake_hook setting.
-- A late flush after the hook, or a write with no hook, must not commit.
CREATE FUNCTION require_worker_change_covered() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('apex.dispatch', true) IS DISTINCT FROM 'on'
       OR coalesce(current_setting('apex.changes', true), '') <> '' THEN
        RAISE EXCEPTION 'Worker change requires the managed transaction hook' USING ERRCODE = '55000';
    END IF;
    RETURN NULL;
END;
$$;

CREATE FUNCTION require_worker_change_not_truncated() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF current_setting('apex.dispatch', true) = 'on'
       OR current_setting('apex.require_wake_hook', true) = 'on' THEN
        RAISE EXCEPTION 'Worker tables require managed row changes' USING ERRCODE = '55000';
    END IF;
    RETURN NULL;
END;
$$;

DO $$
DECLARE
    relation_name text;
BEGIN
    FOREACH relation_name IN ARRAY ARRAY[
        'customer', 'user_account', 'authentication_cleanup_schedule', 'request_cleanup_schedule',
        'notification_cleanup_schedule', 'notification_reconciliation_cursor'
    ] LOOP
        EXECUTE format('CREATE TRIGGER mark_worker_change AFTER INSERT OR UPDATE OR DELETE ON %I
                        FOR EACH ROW EXECUTE FUNCTION mark_worker_change()', relation_name);
    END LOOP;

    FOR relation_name IN SELECT tgrelid::regclass::text FROM pg_trigger
        WHERE tgname = 'mark_worker_change' AND tgfoid = 'mark_worker_change()'::regprocedure
    LOOP
        EXECUTE format('CREATE CONSTRAINT TRIGGER require_worker_change_covered AFTER INSERT OR UPDATE OR DELETE ON %s
                        DEFERRABLE INITIALLY DEFERRED FOR EACH ROW WHEN (
                            current_setting(''apex.dispatch'', true) = ''on''
                            OR current_setting(''apex.require_wake_hook'', true) = ''on''
                        ) EXECUTE FUNCTION require_worker_change_covered()', relation_name);
        EXECUTE format('CREATE TRIGGER require_worker_change_not_truncated BEFORE TRUNCATE ON %s
                        FOR EACH STATEMENT EXECUTE FUNCTION require_worker_change_not_truncated()', relation_name);
    END LOOP;
END;
$$;
