CREATE INDEX idx_branch_status_code ON branch (status, branch_code, id);

CREATE INDEX idx_branch_assignment_branch_timeline
    ON branch_manager_assignment (branch_id, assigned_at DESC, id DESC);
CREATE INDEX idx_branch_assignment_manager_timeline
    ON branch_manager_assignment (manager_id, assigned_at DESC, id DESC);
CREATE INDEX idx_branch_assignment_current_manager
    ON branch_manager_assignment (manager_id, branch_id) WHERE status = 'ACTIVE';

CREATE INDEX idx_manager_status_employee_number
    ON employee (status, employee_number, id) WHERE user_account_role = 'MANAGER';
