ALTER TABLE bank_configuration
    ADD COLUMN initial_branch_funding NUMERIC(19,2),
    ADD COLUMN manager_deactivation_grace_days INTEGER,
    ADD CONSTRAINT chk_bank_configuration_initial_branch_funding
        CHECK (initial_branch_funding > 0 AND initial_branch_funding <= 99999999999999999.99),
    ADD CONSTRAINT chk_bank_configuration_manager_deactivation_grace_days
        CHECK (manager_deactivation_grace_days BETWEEN 15 AND 90);
