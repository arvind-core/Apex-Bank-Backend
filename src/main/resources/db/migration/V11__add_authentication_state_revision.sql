-- Existing identities start at revision 1. Never derive this value from a
-- timestamp or password hash. Authentication-relevant changes advance it.
ALTER TABLE user_account
    ADD COLUMN auth_revision BIGINT NOT NULL DEFAULT 1,
    ADD CONSTRAINT chk_user_account_auth_revision_positive
        CHECK (auth_revision > 0);

CREATE FUNCTION advance_user_account_auth_revision()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.login_id IS DISTINCT FROM OLD.login_id
        OR NEW.password_hash IS DISTINCT FROM OLD.password_hash
        OR NEW.role IS DISTINCT FROM OLD.role
        OR NEW.status IS DISTINCT FROM OLD.status THEN
        NEW.auth_revision := OLD.auth_revision + 1;
    ELSIF NEW.auth_revision IS DISTINCT FROM OLD.auth_revision THEN
        -- Related-identity triggers may advance the revision, but a writer
        -- cannot restore an older value or skip revisions.
        IF NEW.auth_revision IS DISTINCT FROM OLD.auth_revision + 1 THEN
            RAISE EXCEPTION 'Invalid authentication state revision transition'
                USING ERRCODE = '23514';
        END IF;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER trg_user_account_auth_revision
    BEFORE UPDATE ON user_account
    FOR EACH ROW EXECUTE FUNCTION advance_user_account_auth_revision();

-- Application writers MUST lock user_account first, before touching any
-- associated identity row. These triggers also invalidate evidence for direct
-- SQL changes, but do not replace the application lock-ordering protocol.
CREATE FUNCTION advance_customer_auth_revision()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        UPDATE user_account SET auth_revision = auth_revision + 1
            WHERE id = NEW.user_account_id;
    ELSIF TG_OP = 'DELETE' THEN
        UPDATE user_account SET auth_revision = auth_revision + 1
            WHERE id = OLD.user_account_id;
    ELSIF NEW.user_account_id IS DISTINCT FROM OLD.user_account_id
        OR NEW.email IS DISTINCT FROM OLD.email THEN
        UPDATE user_account SET auth_revision = auth_revision + 1
            WHERE id IN (OLD.user_account_id, NEW.user_account_id);
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_customer_auth_revision
    AFTER INSERT OR UPDATE OR DELETE ON customer
    FOR EACH ROW EXECUTE FUNCTION advance_customer_auth_revision();

CREATE FUNCTION advance_employee_auth_revision()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        UPDATE user_account SET auth_revision = auth_revision + 1
            WHERE id = NEW.user_account_id;
    ELSIF TG_OP = 'DELETE' THEN
        UPDATE user_account SET auth_revision = auth_revision + 1
            WHERE id = OLD.user_account_id;
    ELSIF NEW.user_account_id IS DISTINCT FROM OLD.user_account_id
        OR NEW.email IS DISTINCT FROM OLD.email
        OR NEW.status IS DISTINCT FROM OLD.status
        OR NEW.deactivation_scheduled_at IS DISTINCT FROM OLD.deactivation_scheduled_at THEN
        UPDATE user_account SET auth_revision = auth_revision + 1
            WHERE id IN (OLD.user_account_id, NEW.user_account_id);
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER trg_employee_auth_revision
    AFTER INSERT OR UPDATE OR DELETE ON employee
    FOR EACH ROW EXECUTE FUNCTION advance_employee_auth_revision();
