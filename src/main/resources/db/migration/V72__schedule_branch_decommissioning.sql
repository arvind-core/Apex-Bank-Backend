CREATE TABLE branch_decommission (
    id UUID PRIMARY KEY,
    source_branch_id UUID NOT NULL REFERENCES branch (id),
    destination_branch_id UUID NOT NULL REFERENCES branch (id),
    actor_id UUID NOT NULL,
    actor_role VARCHAR(20) GENERATED ALWAYS AS ('ADMIN') STORED,
    FOREIGN KEY (actor_id, actor_role) REFERENCES user_account (id, role),
    key_digest VARCHAR(64) NOT NULL CHECK (key_digest ~ '^[a-f0-9]{64}$'),
    reason VARCHAR(500) NOT NULL CHECK (reason ~ '[^[:space:]]' AND reason !~ '[[:cntrl:]]'),
    requested_at TIMESTAMPTZ NOT NULL CHECK (isfinite(requested_at)),
    original_slot TIMESTAMPTZ NOT NULL CHECK (isfinite(original_slot) AND original_slot > requested_at),
    scheduled_at TIMESTAMPTZ NOT NULL CHECK (isfinite(scheduled_at) AND scheduled_at >= original_slot),
    updated_at TIMESTAMPTZ NOT NULL CHECK (isfinite(updated_at) AND updated_at >= requested_at),
    status VARCHAR(16) NOT NULL CHECK (status IN ('SCHEDULED', 'PROCESSING', 'BLOCKED', 'FAILED', 'COMPLETED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    outcome VARCHAR(60),
    funds_return_event_id UUID UNIQUE REFERENCES financial_transaction (id),
    deposit_relocation_event_id UUID UNIQUE REFERENCES financial_transaction (id),
    CHECK (source_branch_id <> destination_branch_id),
    CHECK ((status IN ('BLOCKED', 'FAILED')) = (outcome IS NOT NULL)),
    CHECK (status = 'COMPLETED' OR (funds_return_event_id IS NULL AND deposit_relocation_event_id IS NULL)),
    UNIQUE (actor_id, key_digest)
);

CREATE INDEX ix_branch_decommission_due ON branch_decommission (scheduled_at, id)
    WHERE status IN ('SCHEDULED', 'PROCESSING');
CREATE UNIQUE INDEX uk_completed_branch_decommission ON branch_decommission (source_branch_id)
    WHERE status = 'COMPLETED';

CREATE TABLE branch_decommission_reservation (
    branch_id UUID PRIMARY KEY REFERENCES branch (id),
    operation_id UUID NOT NULL REFERENCES branch_decommission (id),
    is_source BOOLEAN NOT NULL,
    UNIQUE (operation_id, is_source)
);

CREATE FUNCTION guard_branch_decommission_reservation() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' AND EXISTS (SELECT FROM branch_decommission d WHERE d.id = NEW.operation_id
            AND d.status = 'SCHEDULED' AND NEW.branch_id =
                CASE WHEN NEW.is_source THEN d.source_branch_id ELSE d.destination_branch_id END) THEN
        RETURN NEW;
    ELSIF TG_OP = 'DELETE' AND EXISTS (SELECT FROM branch_decommission d WHERE d.id = OLD.operation_id
            AND d.status IN ('BLOCKED', 'FAILED', 'COMPLETED')) THEN
        RETURN OLD;
    END IF;
    RAISE EXCEPTION 'Reservation changes require the corresponding operation state' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER guard_branch_decommission_reservation BEFORE INSERT OR UPDATE OR DELETE ON branch_decommission_reservation
    FOR EACH ROW EXECUTE FUNCTION guard_branch_decommission_reservation();
CREATE TRIGGER no_truncate_branch_decommission_reservation BEFORE TRUNCATE ON branch_decommission_reservation
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE INDEX ix_branch_transfer_open_source ON branch_transfer_request (source_branch_id)
    WHERE status IN ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL', 'SCHEDULED', 'PROCESSING');
CREATE INDEX ix_branch_transfer_open_destination ON branch_transfer_request (destination_branch_id)
    WHERE status IN ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL', 'SCHEDULED', 'PROCESSING');

CREATE FUNCTION guard_branch_decommission() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    active_branches INTEGER;
BEGIN
    IF TG_OP = 'INSERT' THEN
        SELECT count(*) INTO active_branches FROM (
            SELECT id FROM branch WHERE id IN (NEW.source_branch_id, NEW.destination_branch_id)
            AND status = 'ACTIVE' ORDER BY id FOR NO KEY UPDATE
        ) locked;
        IF active_branches <> 2 OR NEW.status <> 'SCHEDULED' OR NEW.attempts <> 0
                OR NEW.original_slot <> NEW.scheduled_at OR NEW.updated_at <> NEW.requested_at THEN
            RAISE EXCEPTION 'Invalid branch decommission submission' USING ERRCODE = '23514';
        END IF;
        IF EXISTS (SELECT FROM branch_funding_request WHERE branch_id = NEW.source_branch_id AND status = 'PENDING')
            OR EXISTS (SELECT FROM branch_transfer_request
                WHERE (source_branch_id = NEW.source_branch_id OR destination_branch_id = NEW.source_branch_id)
                AND (status IN ('SCHEDULED', 'PROCESSING') OR (status IN
                    ('PENDING_CURRENT_BRANCH_APPROVAL', 'PENDING_DESTINATION_BRANCH_APPROVAL') AND valid_till > NEW.requested_at))) THEN
            RAISE EXCEPTION 'Unresolved branch work prevents decommissioning' USING ERRCODE = '23514';
        END IF;
        RETURN NEW;
    END IF;

    IF (NEW.id, NEW.source_branch_id, NEW.destination_branch_id, NEW.actor_id, NEW.key_digest, NEW.reason,
            NEW.requested_at, NEW.original_slot) IS DISTINCT FROM
            (OLD.id, OLD.source_branch_id, OLD.destination_branch_id, OLD.actor_id, OLD.key_digest, OLD.reason,
            OLD.requested_at, OLD.original_slot)
        OR NEW.updated_at < OLD.updated_at OR NEW.scheduled_at < OLD.scheduled_at
        OR NOT (CASE OLD.status
            WHEN 'SCHEDULED' THEN (NEW.status = 'SCHEDULED' AND NEW.scheduled_at > OLD.scheduled_at
                    AND NEW.attempts = OLD.attempts)
                OR (NEW.status = 'PROCESSING' AND NEW.attempts = OLD.attempts + 1 AND NEW.scheduled_at = OLD.scheduled_at)
            WHEN 'PROCESSING' THEN NEW.status IN ('SCHEDULED', 'BLOCKED', 'FAILED', 'COMPLETED')
                AND NEW.attempts = OLD.attempts
            ELSE FALSE
        END) THEN
        RAISE EXCEPTION 'Invalid branch decommission transition' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_branch_decommission BEFORE INSERT OR UPDATE ON branch_decommission
    FOR EACH ROW EXECUTE FUNCTION guard_branch_decommission();
CREATE TRIGGER permanent_branch_decommission BEFORE DELETE ON branch_decommission
    FOR EACH ROW EXECUTE FUNCTION reject_financial_history_mutation();
CREATE TRIGGER no_truncate_branch_decommission BEFORE TRUNCATE ON branch_decommission
    FOR EACH STATEMENT EXECUTE FUNCTION reject_financial_history_mutation();

CREATE FUNCTION maintain_branch_decommission_reservations() RETURNS TRIGGER LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' THEN
        INSERT INTO branch_decommission_reservation (branch_id, operation_id, is_source)
        SELECT branch_id, NEW.id, branch_id = NEW.source_branch_id
        FROM (VALUES (NEW.source_branch_id), (NEW.destination_branch_id)) AS ends(branch_id)
        ORDER BY branch_id;
    ELSIF NEW.status IN ('BLOCKED', 'FAILED', 'COMPLETED') THEN
        DELETE FROM branch_decommission_reservation WHERE operation_id = NEW.id;
    END IF;
    RETURN NULL;
END;
$$;

CREATE TRIGGER maintain_branch_decommission_reservations AFTER INSERT OR UPDATE ON branch_decommission
    FOR EACH ROW EXECUTE FUNCTION maintain_branch_decommission_reservations();

CREATE FUNCTION prevent_new_decommission_source_work() RETURNS TRIGGER LANGUAGE plpgsql AS $$
DECLARE
    first_branch UUID;
    second_branch UUID;
BEGIN
    IF TG_TABLE_NAME = 'branch_transfer_request' THEN
        first_branch := NEW.source_branch_id;
        second_branch := NEW.destination_branch_id;
    ELSE
        first_branch := NEW.branch_id;
    END IF;

    PERFORM id FROM branch WHERE id IN (first_branch, second_branch) ORDER BY id FOR SHARE;
    IF EXISTS (SELECT FROM branch_decommission_reservation
            WHERE branch_id IN (first_branch, second_branch) AND is_source) THEN
        RAISE EXCEPTION 'A branch is reserved for decommissioning' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER prevent_branch_decommission_opening BEFORE INSERT ON account
    FOR EACH ROW EXECUTE FUNCTION prevent_new_decommission_source_work();
CREATE TRIGGER prevent_branch_decommission_funding BEFORE INSERT ON branch_funding_request
    FOR EACH ROW EXECUTE FUNCTION prevent_new_decommission_source_work();
CREATE TRIGGER prevent_branch_decommission_transfer BEFORE INSERT ON branch_transfer_request
    FOR EACH ROW EXECUTE FUNCTION prevent_new_decommission_source_work();
