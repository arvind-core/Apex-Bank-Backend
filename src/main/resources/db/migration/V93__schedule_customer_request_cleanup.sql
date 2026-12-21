ALTER TABLE bank_configuration
    ADD COLUMN request_cleanup_hour_ist INTEGER NOT NULL DEFAULT 5
        CHECK (request_cleanup_hour_ist BETWEEN 0 AND 23),
    ADD COLUMN request_cleanup_interval_days INTEGER NOT NULL DEFAULT 1
        CHECK (request_cleanup_interval_days BETWEEN 1 AND 30);

CREATE TABLE request_cleanup_schedule (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    last_completed_slot DATE CHECK (isfinite(last_completed_slot)),
    active_slot DATE CHECK (isfinite(active_slot)),
    active_database_cutoff TIMESTAMPTZ(6) CHECK (isfinite(active_database_cutoff)),
    active_application_cutoff TIMESTAMPTZ(6) CHECK (isfinite(active_application_cutoff)),
    CHECK ((active_slot IS NULL) = (active_database_cutoff IS NULL)
       AND (active_slot IS NULL) = (active_application_cutoff IS NULL)),
    CHECK (active_slot IS NULL OR last_completed_slot IS NULL OR active_slot > last_completed_slot)
);

CREATE FUNCTION enforce_request_cleanup_completion_order() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    IF OLD.last_completed_slot IS NOT NULL
       AND (NEW.last_completed_slot IS NULL OR NEW.last_completed_slot < OLD.last_completed_slot) THEN
        RAISE EXCEPTION 'Request cleanup completion date cannot move backward' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER request_cleanup_completion_order
    BEFORE UPDATE OF last_completed_slot ON request_cleanup_schedule
    FOR EACH ROW EXECUTE FUNCTION enforce_request_cleanup_completion_order();

INSERT INTO request_cleanup_schedule (id) VALUES (1);
