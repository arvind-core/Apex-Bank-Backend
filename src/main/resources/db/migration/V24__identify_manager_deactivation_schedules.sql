ALTER TABLE employee ADD COLUMN deactivation_schedule_id UUID;

UPDATE employee SET deactivation_schedule_id = gen_random_uuid()
WHERE status = 'DEACTIVATION_SCHEDULED';

ALTER TABLE employee ADD CONSTRAINT chk_employee_deactivation_schedule_id
    CHECK ((status = 'DEACTIVATION_SCHEDULED') = (deactivation_schedule_id IS NOT NULL));

CREATE FUNCTION maintain_manager_deactivation_schedule_id() RETURNS TRIGGER
LANGUAGE plpgsql AS $$
BEGIN
    IF NEW.status <> 'DEACTIVATION_SCHEDULED' THEN
        NEW.deactivation_schedule_id := NULL;
    ELSIF TG_OP = 'INSERT' THEN
        NEW.deactivation_schedule_id := gen_random_uuid();
    ELSIF OLD.status <> 'DEACTIVATION_SCHEDULED'
        OR NEW.deactivation_scheduled_at IS DISTINCT FROM OLD.deactivation_scheduled_at THEN
        NEW.deactivation_schedule_id := gen_random_uuid();
    ELSE
        NEW.deactivation_schedule_id := OLD.deactivation_schedule_id;
    END IF;
    RETURN NEW;
END;
$$;

CREATE TRIGGER maintain_manager_deactivation_schedule_id BEFORE INSERT OR UPDATE ON employee
    FOR EACH ROW EXECUTE FUNCTION maintain_manager_deactivation_schedule_id();

CREATE INDEX idx_manager_deactivation_due ON employee (deactivation_scheduled_at, id)
    WHERE status = 'DEACTIVATION_SCHEDULED';
