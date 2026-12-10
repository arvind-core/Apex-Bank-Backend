ALTER TABLE branch
    ADD COLUMN required_initial_funding_id UUID GENERATED ALWAYS AS (
        CASE WHEN status = 'ACTIVE' THEN id END
    ) STORED,
    ADD CONSTRAINT fk_active_branch_initial_funding
        FOREIGN KEY (required_initial_funding_id) REFERENCES branch_initial_funding (branch_id)
        DEFERRABLE INITIALLY DEFERRED;

DROP TRIGGER new_active_branch_requires_initial_funding ON branch;
DROP FUNCTION validate_new_active_branch_funding();
