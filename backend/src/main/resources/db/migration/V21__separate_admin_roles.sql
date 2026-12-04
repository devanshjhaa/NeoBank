CREATE TABLE user_roles (
    user_id             BIGINT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    role                TEXT NOT NULL CHECK (role = 'ADMIN'),
    granted_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    granted_by_user_id  BIGINT REFERENCES users(id),
    grant_reason        TEXT NOT NULL CHECK (length(trim(grant_reason)) >= 10),
    PRIMARY KEY (user_id, role),
    CONSTRAINT ck_admin_role_grantor_separation CHECK (
        granted_by_user_id IS NULL OR granted_by_user_id <> user_id
    )
);
