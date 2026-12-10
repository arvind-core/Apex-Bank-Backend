ALTER TABLE employee ADD COLUMN user_account_role VARCHAR(32);

DO $$
BEGIN
    IF EXISTS (
        SELECT 1
        FROM employee e
        LEFT JOIN user_account a ON a.id = e.user_account_id
        WHERE a.role IS NULL OR a.role NOT IN ('MANAGER', 'ADMIN')
    ) THEN
        RAISE EXCEPTION 'Employee identity has an incompatible account role'
            USING ERRCODE = '23514';
    END IF;
END;
$$;

-- V11 advances revisions only for changes to authentication-relevant fields.
UPDATE employee e
SET user_account_role = a.role
FROM user_account a
WHERE a.id = e.user_account_id;

ALTER TABLE employee
    ALTER COLUMN user_account_role SET NOT NULL,
    ADD CONSTRAINT chk_employee_user_account_role
        CHECK (user_account_role IN ('MANAGER', 'ADMIN')),
    ADD CONSTRAINT fk_employee_user_account_role
        FOREIGN KEY (user_account_id, user_account_role) REFERENCES user_account (id, role),
    ADD CONSTRAINT chk_employee_deactivation
        CHECK (
            (status IN ('ACTIVE', 'INACTIVE') AND deactivation_scheduled_at IS NULL)
            OR (status = 'DEACTIVATION_SCHEDULED' AND user_account_role = 'MANAGER'
                AND deactivation_scheduled_at IS NOT NULL AND isfinite(deactivation_scheduled_at))
        ),
    DROP CONSTRAINT fk_employee_user_account;

CREATE FUNCTION reject_employee_identity_change()
RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'Employee number and account association are immutable'
        USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER trg_employee_immutable_identity
    BEFORE UPDATE ON employee
    FOR EACH ROW
    WHEN (
        OLD.employee_number IS DISTINCT FROM NEW.employee_number
        OR OLD.user_account_id IS DISTINCT FROM NEW.user_account_id
        OR OLD.user_account_role IS DISTINCT FROM NEW.user_account_role
    )
    EXECUTE FUNCTION reject_employee_identity_change();
