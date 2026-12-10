CREATE TABLE audit_log (
    id UUID NOT NULL,
    user_account_id UUID,
    actor_role VARCHAR(32),
    branch_id UUID,
    action VARCHAR(100) NOT NULL,
    entity_type VARCHAR(100) NOT NULL,
    entity_id VARCHAR(128) NOT NULL,
    old_state JSONB,
    new_state JSONB,
    reason TEXT,
    created_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT pk_audit_log PRIMARY KEY (id),

    CONSTRAINT chk_audit_log_actor_role
        CHECK (actor_role IN ('CUSTOMER', 'MANAGER', 'ADMIN')),

    CONSTRAINT chk_audit_log_actor_context
        CHECK (
            (user_account_id IS NULL AND actor_role IS NULL)
            OR
            (user_account_id IS NOT NULL AND actor_role IS NOT NULL)
        ),

    CONSTRAINT chk_audit_log_action_not_blank
        CHECK (BTRIM(action) <> ''),

    CONSTRAINT chk_audit_log_entity_type_not_blank
        CHECK (BTRIM(entity_type) <> ''),

    CONSTRAINT chk_audit_log_entity_id_not_blank
        CHECK (BTRIM(entity_id) <> '')
);

CREATE INDEX idx_audit_log_entity_lookup
    ON audit_log (entity_type, entity_id, created_at);