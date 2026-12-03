-- G-12 / DB §6: every Admin action in Product (UC-E04 remove/restore, UC-E07 category changes) is recorded in the same
-- local transaction as the change. Never store tokens or passwords here. target_id has no FK: a deleted category
-- keeps its audit row.
CREATE TABLE admin_audit_log (
    audit_id      uuid         PRIMARY KEY DEFAULT gen_random_uuid(),
    actor_user_id uuid         NOT NULL,
    action        varchar(30)  NOT NULL,
    target_type   varchar(30)  NOT NULL,
    target_id     uuid         NOT NULL,
    reason        text,
    before_after  jsonb,
    request_id    varchar(128),
    happened_at   timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_admin_audit_log_action CHECK (action IN ('REMOVE', 'RESTORE', 'CREATE', 'UPDATE', 'DELETE')),
    CONSTRAINT ck_admin_audit_log_target_type CHECK (target_type IN ('PRODUCT', 'CATEGORY'))
);

CREATE INDEX ix_admin_audit_log_target ON admin_audit_log (target_type, target_id, happened_at);
