ALTER TABLE bank_configuration
    ADD COLUMN authentication_cleanup_hour_ist INTEGER NOT NULL DEFAULT 4
        CHECK (authentication_cleanup_hour_ist BETWEEN 0 AND 23),
    ADD COLUMN authentication_cleanup_interval_days INTEGER NOT NULL DEFAULT 1
        CHECK (authentication_cleanup_interval_days BETWEEN 1 AND 30);

CREATE TABLE authentication_cleanup_schedule (
    id SMALLINT PRIMARY KEY CHECK (id = 1),
    last_completed_slot DATE,
    active_slot DATE,
    active_cutoff TIMESTAMPTZ(6),
    CHECK ((active_slot IS NULL) = (active_cutoff IS NULL)),
    CHECK (active_slot IS NULL OR last_completed_slot IS NULL OR active_slot > last_completed_slot)
);

INSERT INTO authentication_cleanup_schedule (id) VALUES (1);
