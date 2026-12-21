CREATE TABLE statement_request (
    id UUID PRIMARY KEY,
    customer_id UUID NOT NULL REFERENCES customer (id),
    creation_transaction_id xid8 NOT NULL DEFAULT pg_current_xact_id(),
    format VARCHAR(3) NOT NULL CHECK (format IN ('PDF', 'CSV')),
    from_date DATE NOT NULL CHECK (isfinite(from_date)),
    until_date DATE NOT NULL CHECK (isfinite(until_date)),
    direction VARCHAR(8) NOT NULL CHECK (direction IN ('ALL', 'INCOMING', 'OUTGOING')),
    requested_at TIMESTAMPTZ NOT NULL CHECK (isfinite(requested_at)),
    cutoff_at TIMESTAMPTZ NOT NULL CHECK (cutoff_at = requested_at),
    scheduled_at TIMESTAMPTZ NOT NULL CHECK (isfinite(scheduled_at)),
    execution_deadline TIMESTAMPTZ NOT NULL CHECK (execution_deadline = scheduled_at + interval '24 hours'),
    generation_hour_ist INTEGER NOT NULL CHECK (generation_hour_ist BETWEEN 0 AND 5),
    retention_days INTEGER NOT NULL CHECK (retention_days BETWEEN 2 AND 30),
    configuration_version BIGINT NOT NULL CHECK (configuration_version >= 0),
    destination_revision UUID NOT NULL,
    status VARCHAR(10) NOT NULL CHECK (status IN ('REQUESTED', 'PROCESSING', 'READY', 'FAILED')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    due_at TIMESTAMPTZ NOT NULL CHECK (isfinite(due_at) AND due_at >= scheduled_at),
    lease_token UUID,
    lease_until TIMESTAMPTZ CHECK (isfinite(lease_until) AND lease_until BETWEEN scheduled_at AND execution_deadline),
    artifact_id UUID,
    email_state VARCHAR(9) NOT NULL DEFAULT 'WAITING'
        CHECK (email_state IN ('WAITING', 'SENDING', 'ACCEPTED', 'AMBIGUOUS', 'REJECTED')),
    terminal_at TIMESTAMPTZ CHECK (isfinite(terminal_at) AND terminal_at >= scheduled_at),
    purge_after TIMESTAMPTZ,
    ready_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ,
    failure_code VARCHAR(40) CHECK (failure_code IN ('STATEMENT_GENERATION_FAILED', 'STATEMENT_LIMIT_EXCEEDED')),
    UNIQUE (id, customer_id),
    UNIQUE (id, format),
    UNIQUE (id, artifact_id, expires_at),
    CHECK (from_date < until_date AND until_date <= (requested_at AT TIME ZONE 'Asia/Kolkata')::date + 1),
    CHECK (scheduled_at >= requested_at AND scheduled_at < requested_at + interval '24 hours'
        AND (scheduled_at AT TIME ZONE 'Asia/Kolkata')::time = make_time(generation_hour_ist, 0, 0)),
    CHECK ((lease_token IS NULL) = (lease_until IS NULL) AND (lease_token IS NULL OR status = 'PROCESSING')),
    CHECK ((status = 'REQUESTED') = (attempts = 0) OR (status = 'FAILED' AND attempts = 0)),
    CHECK ((status IN ('READY', 'FAILED')) = (terminal_at IS NOT NULL)),
    CHECK ((terminal_at IS NULL) = (purge_after IS NULL)
        AND (terminal_at IS NULL OR purge_after = terminal_at + retention_days * interval '24 hours')),
    CHECK ((status = 'FAILED') = (failure_code IS NOT NULL)),
    CHECK ((status = 'READY') = (ready_at IS NOT NULL) AND (ready_at IS NULL) = (expires_at IS NULL)),
    CHECK (ready_at IS NULL OR (ready_at = terminal_at AND ready_at < execution_deadline
        AND expires_at = ready_at + interval '24 hours')),
    CHECK ((email_state = 'ACCEPTED') = (status = 'READY')
        AND (email_state NOT IN ('AMBIGUOUS', 'REJECTED') OR status = 'FAILED')
        AND (email_state <> 'SENDING' OR (status = 'PROCESSING' AND lease_token IS NOT NULL))
        AND (email_state NOT IN ('SENDING', 'ACCEPTED', 'AMBIGUOUS') OR artifact_id IS NOT NULL)),
    CHECK (status <> 'REQUESTED' OR artifact_id IS NULL)
);

CREATE TABLE statement_request_account (
    statement_request_id UUID NOT NULL,
    account_id UUID NOT NULL,
    customer_id UUID NOT NULL,
    PRIMARY KEY (statement_request_id, account_id),
    FOREIGN KEY (statement_request_id, customer_id) REFERENCES statement_request (id, customer_id) ON DELETE CASCADE,
    FOREIGN KEY (account_id, customer_id) REFERENCES account (id, customer_id)
);

CREATE TABLE statement_object (
    id UUID PRIMARY KEY,
    request_id UUID NOT NULL,
    format VARCHAR(3) NOT NULL CHECK (format IN ('PDF', 'CSV')),
    object_key TEXT GENERATED ALWAYS AS ('statements/' || id::text || '.' || lower(format)) STORED,
    upload_token UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    state VARCHAR(9) NOT NULL CHECK (state IN ('INTENT', 'STORED', 'ABANDONED', 'DELETED')),
    byte_count INTEGER CHECK (byte_count BETWEEN 1 AND 4194304),
    delete_after TIMESTAMPTZ CHECK (isfinite(delete_after) AND delete_after >= created_at),
    cleanup_token UUID,
    cleanup_until TIMESTAMPTZ CHECK (isfinite(cleanup_until) AND cleanup_until > delete_after),
    FOREIGN KEY (request_id, format) REFERENCES statement_request (id, format) ON DELETE CASCADE,
    UNIQUE (id, request_id, format),
    UNIQUE (request_id, upload_token),
    CHECK (state <> 'STORED' OR byte_count IS NOT NULL),
    CHECK (state NOT IN ('ABANDONED', 'DELETED') OR delete_after IS NOT NULL),
    CHECK ((cleanup_token IS NULL) = (cleanup_until IS NULL)
        AND (cleanup_token IS NULL OR (delete_after IS NOT NULL AND state IN ('STORED', 'ABANDONED'))))
);

ALTER TABLE statement_request ADD CONSTRAINT fk_statement_artifact
    FOREIGN KEY (artifact_id, id, format) REFERENCES statement_object (id, request_id, format)
    DEFERRABLE INITIALLY DEFERRED;

CREATE TABLE statement_resend (
    id UUID PRIMARY KEY,
    request_id UUID NOT NULL,
    artifact_id UUID NOT NULL,
    destination_revision UUID NOT NULL,
    created_at TIMESTAMPTZ NOT NULL CHECK (isfinite(created_at)),
    send_before TIMESTAMPTZ NOT NULL CHECK (isfinite(send_before) AND send_before > created_at),
    due_at TIMESTAMPTZ NOT NULL CHECK (isfinite(due_at) AND due_at >= created_at),
    status VARCHAR(9) NOT NULL CHECK (status IN ('QUEUED', 'SENDING', 'ACCEPTED', 'FAILED', 'AMBIGUOUS')),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts BETWEEN 0 AND 3),
    lease_token UUID,
    lease_until TIMESTAMPTZ CHECK (isfinite(lease_until) AND lease_until BETWEEN created_at AND send_before),
    FOREIGN KEY (request_id, artifact_id, send_before)
        REFERENCES statement_request (id, artifact_id, expires_at) ON DELETE CASCADE,
    CHECK ((lease_token IS NULL) = (lease_until IS NULL) AND (status = 'SENDING') = (lease_token IS NOT NULL))
);

CREATE UNIQUE INDEX uk_statement_pending_customer ON statement_request (customer_id)
    WHERE status IN ('REQUESTED', 'PROCESSING');
CREATE INDEX ix_statement_customer_page ON statement_request (customer_id, requested_at DESC, id DESC);
CREATE INDEX ix_statement_customer_ready ON statement_request (customer_id, expires_at DESC) WHERE status = 'READY';
CREATE INDEX ix_statement_due ON statement_request (due_at, id) WHERE status IN ('REQUESTED', 'PROCESSING');
CREATE INDEX ix_statement_execution_deadline ON statement_request (execution_deadline, id)
    WHERE status IN ('REQUESTED', 'PROCESSING');
CREATE INDEX ix_statement_purge ON statement_request (purge_after, id) WHERE purge_after IS NOT NULL;
CREATE INDEX ix_statement_object_cleanup ON statement_object (delete_after, id)
    WHERE state IN ('STORED', 'ABANDONED');
CREATE INDEX ix_statement_resend_due ON statement_resend (due_at, id) WHERE status = 'QUEUED';
CREATE INDEX ix_statement_resend_expiry ON statement_resend (coalesce(lease_until, send_before), id)
    WHERE status IN ('QUEUED', 'SENDING');
CREATE INDEX ix_statement_resend_request ON statement_resend (request_id);
CREATE UNIQUE INDEX uk_statement_resend_pending ON statement_resend (request_id) WHERE status IN ('QUEUED', 'SENDING');

CREATE FUNCTION guard_statement_request_update() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF (NEW.id, NEW.customer_id, NEW.creation_transaction_id, NEW.format, NEW.from_date, NEW.until_date, NEW.direction,
        NEW.requested_at, NEW.cutoff_at, NEW.scheduled_at, NEW.execution_deadline,
        NEW.generation_hour_ist, NEW.retention_days, NEW.configuration_version, NEW.destination_revision)
        IS DISTINCT FROM
        (OLD.id, OLD.customer_id, OLD.creation_transaction_id, OLD.format, OLD.from_date, OLD.until_date, OLD.direction,
        OLD.requested_at, OLD.cutoff_at, OLD.scheduled_at, OLD.execution_deadline,
        OLD.generation_hour_ist, OLD.retention_days, OLD.configuration_version, OLD.destination_revision)
        OR OLD.status IN ('READY', 'FAILED')
        OR (OLD.status = 'PROCESSING' AND NEW.status = 'REQUESTED')
        OR (OLD.status = 'REQUESTED' AND NEW.status = 'READY')
        OR (OLD.artifact_id IS NOT NULL AND NEW.artifact_id IS DISTINCT FROM OLD.artifact_id) THEN
        RAISE EXCEPTION 'Invalid statement request transition' USING ERRCODE = '23514';
    END IF;
    IF NEW.artifact_id IS NOT NULL AND (OLD.artifact_id IS NULL OR NEW.status = 'READY')
        AND NOT EXISTS (SELECT 1 FROM statement_object o WHERE o.id = NEW.artifact_id AND o.request_id = NEW.id
            AND o.state = 'STORED' AND (NEW.status <> 'READY' OR o.delete_after = NEW.expires_at)) THEN
        RAISE EXCEPTION 'Statement artifact has not been confirmed' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER guard_statement_request_update BEFORE UPDATE ON statement_request
    FOR EACH ROW EXECUTE FUNCTION guard_statement_request_update();

CREATE FUNCTION require_statement_selection() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM statement_request_account WHERE statement_request_id = NEW.id) THEN
        RAISE EXCEPTION 'Statement account selection is required' USING ERRCODE = '23514';
    END IF;
    RETURN NULL;
END;
$$;

CREATE CONSTRAINT TRIGGER require_statement_selection AFTER INSERT ON statement_request
    DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION require_statement_selection();

CREATE FUNCTION guard_statement_selection() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF TG_OP = 'INSERT' AND EXISTS (
        SELECT 1 FROM statement_request r WHERE r.id = NEW.statement_request_id
            AND r.creation_transaction_id = pg_current_xact_id()
    ) THEN RETURN NEW;
    ELSIF TG_OP = 'DELETE' AND NOT EXISTS (
        SELECT 1 FROM statement_request r WHERE r.id = OLD.statement_request_id
    ) THEN RETURN OLD;
    END IF;
    RAISE EXCEPTION 'Statement account selection is immutable' USING ERRCODE = '23514';
END;
$$;

CREATE TRIGGER guard_statement_selection BEFORE INSERT OR UPDATE OR DELETE ON statement_request_account
    FOR EACH ROW EXECUTE FUNCTION guard_statement_selection();
