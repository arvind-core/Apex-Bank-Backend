ALTER TABLE bank_configuration
    ADD COLUMN statement_generation_hour_ist INTEGER NOT NULL DEFAULT 0
        CHECK (statement_generation_hour_ist BETWEEN 0 AND 5),
    ADD COLUMN statement_request_retention_days INTEGER NOT NULL DEFAULT 7
        CHECK (statement_request_retention_days BETWEEN 2 AND 30);
