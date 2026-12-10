ALTER TABLE employee
    ADD CONSTRAINT uk_employee_id_role UNIQUE (id, user_account_role),
    ADD CONSTRAINT uk_employee_id_status UNIQUE (id, status);

CREATE TABLE branch (
    id UUID PRIMARY KEY,
    branch_code VARCHAR(32) NOT NULL UNIQUE CHECK (branch_code ~ '^[A-Z0-9][A-Z0-9_-]{0,31}$'),
    name VARCHAR(150) NOT NULL CHECK (name ~ '[^[:space:]]'),
    address VARCHAR(255) NOT NULL CHECK (address ~ '[^[:space:]]'),
    current_manager_id UUID,
    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'INACTIVE', 'CLOSED')),
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    updated_at TIMESTAMPTZ NOT NULL CHECK (isfinite(updated_at) AND updated_at >= created_at),
    manager_role VARCHAR(32) GENERATED ALWAYS AS ('MANAGER'::VARCHAR(32)) STORED,
    active_status VARCHAR(32) GENERATED ALWAYS AS (
        CASE WHEN status = 'ACTIVE' THEN 'ACTIVE'::VARCHAR(32) END
    ) STORED,
    CONSTRAINT chk_branch_requires_manager CHECK (status <> 'ACTIVE' OR current_manager_id IS NOT NULL),
    CONSTRAINT fk_branch_manager_role
        FOREIGN KEY (current_manager_id, manager_role) REFERENCES employee (id, user_account_role),
    CONSTRAINT fk_branch_active_manager_lifecycle
        FOREIGN KEY (current_manager_id, active_status) REFERENCES employee (id, status)
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT uk_branch_current_manager_status UNIQUE (id, current_manager_id, status)
);

CREATE INDEX idx_branch_manager_role ON branch (current_manager_id, manager_role);
CREATE INDEX idx_branch_manager_lifecycle ON branch (current_manager_id, active_status)
    WHERE active_status IS NOT NULL;

CREATE TABLE branch_manager_assignment (
    id UUID PRIMARY KEY,
    branch_id UUID NOT NULL REFERENCES branch (id),
    manager_id UUID NOT NULL,
    assigned_at TIMESTAMPTZ NOT NULL CHECK (isfinite(assigned_at)),
    ended_at TIMESTAMPTZ,
    status VARCHAR(16) NOT NULL CHECK (status IN ('ACTIVE', 'ENDED')),
    manager_role VARCHAR(32) GENERATED ALWAYS AS ('MANAGER'::VARCHAR(32)) STORED,
    active_status VARCHAR(16) GENERATED ALWAYS AS (
        CASE WHEN status = 'ACTIVE' THEN 'ACTIVE'::VARCHAR(16) END
    ) STORED,
    CONSTRAINT chk_branch_assignment_end CHECK ((status = 'ACTIVE') = (ended_at IS NULL)),
    CONSTRAINT chk_branch_assignment_time_range CHECK (isfinite(ended_at) AND ended_at >= assigned_at),
    CONSTRAINT fk_branch_assignment_manager_role
        FOREIGN KEY (manager_id, manager_role) REFERENCES employee (id, user_account_role),
    CONSTRAINT fk_branch_assignment_current_manager
        FOREIGN KEY (branch_id, manager_id, active_status) REFERENCES branch (id, current_manager_id, status)
        DEFERRABLE INITIALLY DEFERRED,
    CONSTRAINT uk_branch_assignment_active_status UNIQUE (branch_id, manager_id, active_status)
);

CREATE UNIQUE INDEX uk_branch_one_active_assignment ON branch_manager_assignment (branch_id)
    WHERE status = 'ACTIVE';
CREATE INDEX idx_branch_assignment_manager ON branch_manager_assignment (manager_id, manager_role);

ALTER TABLE branch
    ADD CONSTRAINT fk_branch_current_assignment
        FOREIGN KEY (id, current_manager_id, active_status)
        REFERENCES branch_manager_assignment (branch_id, manager_id, active_status)
        DEFERRABLE INITIALLY DEFERRED;

CREATE FUNCTION guard_branch_identity() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'UPDATE' THEN
        RAISE EXCEPTION 'Branch identities are permanent' USING ERRCODE = '23514';
    END IF;
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.branch_code IS DISTINCT FROM OLD.branch_code
        OR NEW.created_at IS DISTINCT FROM OLD.created_at
        OR (OLD.status = 'CLOSED' AND NEW.status <> 'CLOSED') THEN
        RAISE EXCEPTION 'Branch identity and closure are immutable' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_branch_identity_update_or_delete BEFORE UPDATE OR DELETE ON branch
    FOR EACH ROW EXECUTE FUNCTION guard_branch_identity();
CREATE TRIGGER guard_branch_identity_truncate BEFORE TRUNCATE ON branch
    FOR EACH STATEMENT EXECUTE FUNCTION guard_branch_identity();

CREATE FUNCTION guard_branch_assignment_history() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP <> 'UPDATE' THEN
        RAISE EXCEPTION 'Branch assignment history is permanent' USING ERRCODE = '23514';
    END IF;
    IF OLD.status <> 'ACTIVE' OR NEW.status <> 'ENDED'
        OR NEW.id IS DISTINCT FROM OLD.id
        OR NEW.branch_id IS DISTINCT FROM OLD.branch_id
        OR NEW.manager_id IS DISTINCT FROM OLD.manager_id
        OR NEW.assigned_at IS DISTINCT FROM OLD.assigned_at THEN
        RAISE EXCEPTION 'Branch assignment history permits only ending an active assignment'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_branch_assignment_update_or_delete BEFORE UPDATE OR DELETE ON branch_manager_assignment
    FOR EACH ROW EXECUTE FUNCTION guard_branch_assignment_history();
CREATE TRIGGER guard_branch_assignment_truncate BEFORE TRUNCATE ON branch_manager_assignment
    FOR EACH STATEMENT EXECUTE FUNCTION guard_branch_assignment_history();
