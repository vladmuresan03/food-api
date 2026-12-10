-- Optional guest-first user accounts, opaque SHA-256 Bearer sessions,
-- and offline-first optimistic-locking cloud sync snapshots.

CREATE TABLE app_user (
    id UUID PRIMARY KEY,
    email VARCHAR(254) NOT NULL UNIQUE,
    display_name VARCHAR(80) NOT NULL,
    password_hash VARCHAR(100) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_login_at TIMESTAMPTZ
);

CREATE TABLE user_session (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL REFERENCES app_user(id) ON DELETE CASCADE,
    token_hash CHAR(64) NOT NULL UNIQUE,
    device_label VARCHAR(120),
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    last_used_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    expires_at TIMESTAMPTZ NOT NULL,
    revoked_at TIMESTAMPTZ
);
CREATE INDEX ix_user_session_user ON user_session(user_id, revoked_at);
CREATE INDEX ix_user_session_expires ON user_session(expires_at);

CREATE TABLE user_sync_snapshot (
    user_id UUID PRIMARY KEY REFERENCES app_user(id) ON DELETE CASCADE,
    revision BIGINT NOT NULL DEFAULT 1 CHECK (revision >= 1),
    taste_profile_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    taste_profile_updated_at BIGINT NOT NULL DEFAULT 0 CHECK (taste_profile_updated_at >= 0),
    dish_states_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    entries_json JSONB NOT NULL DEFAULT '[]'::jsonb,
    deleted_entries_json JSONB NOT NULL DEFAULT '{}'::jsonb,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
);
